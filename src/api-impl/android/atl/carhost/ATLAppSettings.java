package android.atl.carhost;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The app's whole settings tree and its login on the car app channel: the settingsTree,
 * settingsChange and appLogin messages (teslalinux docs/UPSTREAM-NOTES.md, "The app's whole
 * settings tree" and "The app's login"), served from the app adapter that
 * ATL_APP_SETTINGS_PROVIDER names ({@link ATLAppSettingsProvider}). ATL_APP_SETTINGS_PATH, when
 * set, is the dex jar it comes from, loaded in a class loader of its own whose parent is the app's:
 * the adapter sees the app's classes, and the app's class loader context (which its compiled code
 * records) stays the same with or without it. Without a path the class comes from the app's loader.
 *
 * <p>The provider is made when a renderer first opens the settings, and released a while after the
 * last one closed them (the app's settings model holds the app's settings repository and its
 * listeners). Its methods run on the app's main thread; the channel's messages arrive on the car
 * host's thread and go out from it. A renderer that opened the tree gets it at once and again
 * whenever it changed: after a change (at once, and twice more as the app's native side answers),
 * when the provider reports one, and when the car's night mode changes (the night drawables). A
 * tree equal to the last one sent is not sent again, except to a renderer that asks for it.
 */
final class ATLAppSettings {
	private static final String TAG = "ATLAppSettings";
	/** how long the provider stays after the last renderer closed the settings */
	private static final long RELEASE_AFTER_MS = 120_000;
	/** the reads again after a change: the app's native side answers some changes later */
	private static final long[] REREAD_AFTER_MS = {0, 250, 1500};
	/** a renderer waits this long for the first tree before it is told the tree is coming */
	private static final long PENDING_AFTER_MS = 500;

	private final ATLCarAppChannel channel;
	private final Handler hostHandler;
	private final Handler main = new Handler(Looper.getMainLooper());
	private final String providerClass;
	private final String providerPath;
	private final Context context;
	private volatile boolean night;

	/* host thread: the renderers that show the tree, and those in the login flow */
	private final java.util.LinkedHashSet<Object> treeRenderers = new java.util.LinkedHashSet<>();
	private final java.util.LinkedHashSet<Object> loginRenderers = new java.util.LinkedHashSet<>();
	/* host thread: renderers waiting for their first tree */
	private final java.util.HashSet<Object> waiting = new java.util.HashSet<>();

	/* main thread */
	private ATLAppSettingsProvider provider;
	private ClassLoader providerLoader;
	private boolean providerFailed;
	private String providerError;
	private String lastTree;
	private int rev;
	private boolean readScheduled;
	private final Runnable release = new Runnable() {
		@Override
		public void run() {
			releaseProvider();
		}
	};

	private ATLAppSettings(ATLCarAppChannel channel, Handler hostHandler, Context context, String providerClass, String providerPath) {
		this.channel = channel;
		this.hostHandler = hostHandler;
		this.context = context;
		this.providerClass = providerClass;
		this.providerPath = providerPath;
	}

	/** the settings host for the provider the environment names, or one that answers "unsupported" */
	static ATLAppSettings create(ATLCarAppChannel channel, Handler hostHandler, Context context) {
		String name = System.getenv("ATL_APP_SETTINGS_PROVIDER");
		String path = System.getenv("ATL_APP_SETTINGS_PATH");
		return new ATLAppSettings(channel, hostHandler, context, name == null || name.isEmpty() ? null : name,
		                          path == null || path.isEmpty() ? null : path);
	}

	/** host thread: the car's night mode; a tree on show is sent again with the night drawables */
	void setNight(boolean night) {
		if (this.night == night)
			return;
		this.night = night;
		if (!treeRenderers.isEmpty())
			main.post(new Runnable() {
				@Override
				public void run() {
					sendTree(null, true);
				}
			});
	}

	/** host thread: a renderer's message; true when it was one of the settings tree's or the login's */
	boolean onMessage(final Object renderer, String type, final JSONObject m) {
		if ("settingsTree".equals(type)) {
			if ("open".equals(m.optString("op"))) {
				boolean first = treeRenderers.add(renderer);
				waiting.add(renderer);
				hostHandler.postDelayed(new Runnable() {
					@Override
					public void run() {
						/* the app's settings model takes a while to build the first time */
						if (waiting.contains(renderer))
							channel.sendTo(renderer, "{\"type\":\"settingsTree\",\"available\":true,\"pending\":true}");
					}
				}, PENDING_AFTER_MS);
				main.post(new Runnable() {
					@Override
					public void run() {
						main.removeCallbacks(release);
						sendTree(renderer, true);
					}
				});
				if (first)
					ATLCarHost.log("app settings tree opened by a renderer (" + treeRenderers.size() + " showing)");
			} else if ("close".equals(m.optString("op"))) {
				closeTree(renderer);
			}
			return true;
		}
		if ("settingsChange".equals(type)) {
			final int seq = m.optInt("seq");
			final String path = m.optString("path", "");
			main.post(new Runnable() {
				@Override
				public void run() {
					apply(renderer, seq, path, m);
				}
			});
			return true;
		}
		if ("appLogin".equals(type)) {
			final String op = m.optString("op", "");
			if ("start".equals(op))
				loginRenderers.add(renderer);
			main.post(new Runnable() {
				@Override
				public void run() {
					login(renderer, m);
				}
			});
			if ("cancel".equals(op))
				loginRenderers.remove(renderer);
			return true;
		}
		return false;
	}

	/** host thread: a renderer went away */
	void onRendererGone(Object renderer) {
		loginRenderers.remove(renderer);
		closeTree(renderer);
	}

	private void closeTree(Object renderer) {
		waiting.remove(renderer);
		if (treeRenderers.remove(renderer) && treeRenderers.isEmpty() && loginRenderers.isEmpty())
			main.postDelayed(release, RELEASE_AFTER_MS);
	}

	/* main thread: the provider, made the first time it is needed; null when there is none */
	private ATLAppSettingsProvider provider() {
		if (provider != null || providerFailed)
			return provider;
		if (providerClass == null) {
			providerFailed = true;
			providerError = null;
			return null;
		}
		try {
			/* one loader for the process: a provider made again after a release reuses its classes */
			if (providerLoader == null)
				providerLoader = providerPath == null ? context.getClassLoader()
				                                      : new dalvik.system.PathClassLoader(providerPath, context.getClassLoader());
			Class<?> c = Class.forName(providerClass, true, providerLoader);
			ATLAppSettingsProvider p = (ATLAppSettingsProvider)c.getConstructor().newInstance();
			p.attach(new ATLAppSettingsProvider.Host() {
				@Override
				public Context context() {
					return context;
				}

				@Override
				public int icon(Drawable drawable, String key, int sizePx) {
					return ATLAppSettings.this.icon(drawable, key, sizePx);
				}

				@Override
				public void changed() {
					scheduleRead(0);
				}

				@Override
				public void loginChanged() {
					main.post(new Runnable() {
						@Override
						public void run() {
							sendLoginState(null);
						}
					});
				}

				@Override
				public boolean night() {
					return night;
				}
			});
			if (!p.supported()) {
				ATLCarHost.log("app settings provider " + providerClass + ": this app version is not supported");
				providerFailed = true;
				return null;
			}
			provider = p;
			ATLCarHost.log("app settings provider " + providerClass + " ready");
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			Log.e(TAG, "app settings provider " + providerClass + " not usable", e);
			providerFailed = true;
			providerError = String.valueOf(e);
		}
		return provider;
	}

	private void releaseProvider() {
		if (provider == null)
			return;
		try {
			provider.close();
		} catch (RuntimeException e) {
			Log.w(TAG, "app settings provider close", e);
		}
		provider = null;
		lastTree = null;
		ATLCarHost.log("app settings provider released");
	}

	/* main thread: reads the tree and sends it to one renderer (asked) or to all showing it (when changed) */
	private void sendTree(final Object to, boolean force) {
		ATLAppSettingsProvider p = provider();
		String msg;
		if (p == null) {
			msg = providerError == null ? "{\"type\":\"settingsTree\",\"available\":false,\"reason\":\"unsupported\"}"
			                            : unavailable("error", providerError);
		} else {
			JSONObject root;
			try {
				root = p.tree();
			} catch (Exception e) {
				Log.e(TAG, "app settings tree", e);
				msg = unavailable("error", String.valueOf(e));
				deliver(to, msg);
				return;
			}
			String tree = root.toString();
			if (to == null && !force && tree.equals(lastTree))
				return;
			lastTree = tree;
			rev++;
			msg = "{\"type\":\"settingsTree\",\"rev\":" + rev + ",\"available\":true,\"night\":" + night + ",\"root\":" + tree + "}";
		}
		deliver(to, msg);
	}

	private static String unavailable(String reason, String detail) {
		try {
			return new JSONObject().put("type", "settingsTree").put("available", false).put("reason", reason).put("detail", detail).toString();
		} catch (JSONException e) {
			throw new IllegalStateException(e);
		}
	}

	/* any thread: the message to one renderer, or to all that show the tree; on the host thread */
	private void deliver(final Object to, final String msg) {
		hostHandler.post(new Runnable() {
			@Override
			public void run() {
				if (to != null) {
					waiting.remove(to);
					if (treeRenderers.contains(to))
						channel.sendTo(to, msg);
					return;
				}
				for (Object r : treeRenderers) {
					waiting.remove(r);
					channel.sendTo(r, msg);
				}
			}
		});
	}

	/* any thread: the tree read again shortly (changes come in bursts) */
	private void scheduleRead(long delayMs) {
		main.postDelayed(new Runnable() {
			@Override
			public void run() {
				if (readScheduled)
					return;
				readScheduled = true;
				main.post(new Runnable() {
					@Override
					public void run() {
						readScheduled = false;
						if (provider != null)
							sendTree(null, false);
					}
				});
			}
		}, delayMs);
	}

	/* main thread: a renderer's change, answered with settingsResult, then the tree read again */
	private void apply(Object renderer, int seq, String path, JSONObject change) {
		ATLAppSettingsProvider p = provider();
		String error = null;
		if (p == null) {
			error = "The app's settings are not available";
		} else {
			try {
				p.apply(path, change);
			} catch (ATLAppSettingsProvider.Refused e) {
				error = e.getMessage() != null ? e.getMessage() : "The app did not take this change";
			} catch (Exception e) {
				Log.e(TAG, "app settings change at " + path, e);
				error = "The app could not take this change";
			}
		}
		try {
			JSONObject r = new JSONObject().put("type", "settingsResult").put("seq", seq).put("ok", error == null);
			if (error != null)
				r.put("error", error);
			final String msg = r.toString();
			final Object to = renderer;
			hostHandler.post(new Runnable() {
				@Override
				public void run() {
					channel.sendTo(to, msg);
				}
			});
		} catch (JSONException e) {
			throw new IllegalStateException(e);
		}
		if (p != null)
			for (long d : REREAD_AFTER_MS)
				scheduleRead(d);
	}

	/* main thread: an appLogin message, then the flow's state to the renderers in it */
	private void login(Object renderer, JSONObject op) {
		ATLAppSettingsProvider p = provider();
		boolean handled = false;
		if (p != null) {
			try {
				handled = p.login(op);
			} catch (Exception e) {
				Log.e(TAG, "app login " + op.optString("op"), e);
			}
		}
		if (!handled) {
			final Object to = renderer;
			hostHandler.post(new Runnable() {
				@Override
				public void run() {
					channel.sendTo(to, "{\"type\":\"appLogin\",\"available\":false,\"active\":false}");
				}
			});
			return;
		}
		sendLoginState(renderer);
	}

	/* main thread: the login flow's state to one renderer, or to all in the flow */
	private void sendLoginState(final Object to) {
		if (provider == null)
			return;
		JSONObject s = provider.loginState();
		if (s == null)
			return;
		final String msg;
		try {
			msg = s.put("type", "appLogin").put("available", true).toString();
		} catch (JSONException e) {
			throw new IllegalStateException(e);
		}
		final boolean ended = !s.optBoolean("active");
		hostHandler.post(new Runnable() {
			@Override
			public void run() {
				if (to != null) {
					channel.sendTo(to, msg);
				} else {
					for (Object r : loginRenderers)
						channel.sendTo(r, msg);
				}
				if (ended) {
					loginRenderers.clear();
					if (treeRenderers.isEmpty())
						main.postDelayed(release, RELEASE_AFTER_MS);
				}
			}
		});
		/* a login changes the account rows of the tree */
		if (ended)
			scheduleRead(0);
	}

	/* main thread: a drawable as a channel icon id (sent once) */
	private final java.util.HashMap<String, Integer> iconIds = new java.util.HashMap<>();

	private int icon(Drawable drawable, String key, int sizePx) {
		if (drawable == null)
			return 0;
		String k = key + "@" + sizePx;
		Integer id = key != null ? iconIds.get(k) : null;
		if (id != null)
			return id;
		/* ids of their own, apart from the templates' small counters: the key's hash in the
		 * upper half of the positive ints, made unique by probing */
		int h = ((key != null ? key : String.valueOf(System.identityHashCode(drawable))) + "@" + sizePx).hashCode();
		int candidate = 0x40000000 | (h & 0x3fffffff);
		while (iconIds.containsValue(candidate))
			candidate = 0x40000000 | ((candidate + 1) & 0x3fffffff);
		byte[] png = render(drawable, sizePx);
		if (png == null)
			return 0;
		channel.sendIcon(candidate, png);
		if (key != null)
			iconIds.put(k, candidate);
		return candidate;
	}

	private static byte[] render(Drawable drawable, int sizePx) {
		try {
			int w = drawable.getIntrinsicWidth(), h = drawable.getIntrinsicHeight();
			if (w <= 0 || h <= 0) {
				w = h = sizePx;
			} else {
				float scale = (float)sizePx / Math.max(w, h);
				w = Math.max(1, Math.round(w * scale));
				h = Math.max(1, Math.round(h * scale));
			}
			android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
			android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
			drawable.setBounds(0, 0, w, h);
			drawable.draw(canvas);
			java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
			bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
			bitmap.recycle();
			return out.toByteArray();
		} catch (java.io.IOException | RuntimeException e) {
			Log.w(TAG, "settings icon not renderable", e);
			return null;
		}
	}
}
