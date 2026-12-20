package android.atl;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Checkable;
import android.widget.EditText;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * teslalinux test aid: what the app shows, for test drivers (tools/cardrive), the way UI Automator
 * reads an Android screen. Off unless ATL_INSPECT_PORT is set; then a server on 127.0.0.1 at that
 * port answers one JSON object per request line:
 *
 *   {"op":"ping"}             {"ok":true,"ms":N}: how long the main thread took to run a task
 *   {"op":"tree"[,"all":true]} the windows on screen, top last: the resumed activity, its dialogs,
 *                             the windows added through the WindowManager (popups); each with its
 *                             View tree, and inside every Compose view its merged semantics tree
 *                             (the nodes accessibility services and UI tests see)
 *
 * Node keys: c class (an app class as Name<FrameworkBase>), id resource name, t text, h hint,
 * d content description, tag Compose test tag, r Compose role, b [left,top,right,bottom] in display
 * pixels (the app's window is the compositor's whole output), and flags when set: k clickable,
 * lk long-clickable, dis disabled, f focused, ch checked state, sel selected, ed editable text,
 * sc scrollable, n children. Views that are not visible (visibility, zero alpha, zero size, outside
 * their ancestors) are left out unless "all" is given. Everything is read on the main thread, as the
 * framework itself does; a main thread that does not answer in 4 s is reported as busy.
 */
public final class Inspector {
	private static final String TAG = "Inspector";
	private static boolean sStarted;

	private Inspector() {
	}

	/** the process started without an activity (Application.tlStartedWithoutActivity), or an
	 * activity resumed (Activity.onResume): the server starts once */
	public static synchronized void start() {
		String port = System.getenv("ATL_INSPECT_PORT");
		if (port == null || sStarted)
			return;
		final int p;
		try {
			p = Integer.parseInt(port.trim());
		} catch (NumberFormatException e) {
			Log.w(TAG, "ATL_INSPECT_PORT is not a port number: " + port);
			return;
		}
		sStarted = true;
		Thread t = new Thread(new Runnable() {
			public void run() {
				serve(p);
			}
		}, "atl-inspector");
		t.setDaemon(true);
		t.start();
	}

	private static void serve(int port) {
		try (ServerSocket server = new ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"))) {
			server.setReuseAddress(true);
			Log.i(TAG, "listening on 127.0.0.1:" + port);
			while (true) {
				final Socket s = server.accept();
				Thread c = new Thread(new Runnable() {
					public void run() {
						client(s);
					}
				}, "atl-inspector-client");
				c.setDaemon(true);
				c.start();
			}
		} catch (Exception e) {
			Log.w(TAG, "inspector stopped: " + e);
		}
	}

	private static void client(Socket s) {
		try (Socket sock = s) {
			BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
			OutputStream out = sock.getOutputStream();
			String line;
			while ((line = in.readLine()) != null) {
				line = line.trim();
				if (line.isEmpty())
					continue;
				String reply = answer(line);
				out.write((reply + "\n").getBytes(StandardCharsets.UTF_8));
				out.flush();
			}
		} catch (Exception e) {
			// the driver went away
		}
	}

	private static String answer(String line) {
		final String op = stringField(line, "op");
		final boolean all = line.contains("\"all\":true") || line.contains("\"all\": true");
		if (op == null)
			return "{\"error\":\"no op\"}";
		if (!op.equals("ping") && !op.equals("tree"))
			return "{\"error\":" + quote("unknown op " + op) + "}";
		final String[] result = new String[1];
		final CountDownLatch done = new CountDownLatch(1);
		final long t0 = SystemClock.uptimeMillis();
		new Handler(Looper.getMainLooper()).post(new Runnable() {
			public void run() {
				try {
					if (op.equals("ping"))
						result[0] = "{\"ok\":true,\"ms\":" + (SystemClock.uptimeMillis() - t0) + "}";
					else
						result[0] = tree(all);
				} catch (Throwable t) {
					result[0] = "{\"error\":" + quote(String.valueOf(t)) + "}";
				} finally {
					done.countDown();
				}
			}
		});
		try {
			if (!done.await(4, TimeUnit.SECONDS))
				return "{\"error\":\"main thread busy\",\"busy\":true}";
		} catch (InterruptedException e) {
			return "{\"error\":\"interrupted\"}";
		}
		return result[0];
	}

	/* ---------------------------------------------------------------- the tree */

	private static String tree(boolean all) {
		StringBuilder sb = new StringBuilder(16384);
		sb.append("{\"windows\":[");
		boolean first = true;
		/* the task's activities, root first: the top one comes last, as windows do */
		List<Activity> acts = Activity.tlActivities();
		for (Activity a : acts) {
			if (a.isDestroyed() || a.isFinishing() || a.getWindow() == null)
				continue;
			View decor = a.getWindow().getDecorView();
			if (decor == null || !decor.isAttachedToWindow() || decor.getVisibility() != View.VISIBLE)
				continue;
			first = window(sb, first, "activity", a.getClass().getName(), decor, all);
		}
		for (Dialog d : Dialog.tlShowingDialogs()) {
			/* a dialog of a stopped activity, hidden or leaked is not drawn */
			if (d.getWindow() == null || !d.tlOnScreen())
				continue;
			first = window(sb, first, "dialog", d.getClass().getName(), d.getWindow().getDecorView(), all);
		}
		for (View root : android.view.WindowManagerImpl.tlWindowRoots()) {
			if (!root.isAttachedToWindow() || root.getVisibility() != View.VISIBLE)
				continue;
			first = window(sb, first, "popup", root.getClass().getName(), root, all);
		}
		sb.append("]");
		View focus = null;
		for (Activity a : acts) {
			if (!a.isDestroyed() && a.getWindow() != null && a.getCurrentFocus() != null)
				focus = a.getCurrentFocus();
		}
		if (focus != null) {
			sb.append(",\"focus\":{\"c\":").append(quote(className(focus)));
			appendId(sb, focus);
			if (focus instanceof EditText)
				sb.append(",\"ed\":1");
			sb.append('}');
		}
		return sb.append('}').toString();
	}

	private static boolean window(StringBuilder sb, boolean first, String kind, String name, View root, boolean all) {
		if (root == null)
			return first;
		if (!first)
			sb.append(',');
		Rect r = new Rect();
		root.getGlobalVisibleRect(r);
		sb.append("{\"kind\":\"").append(kind).append("\",\"name\":").append(quote(name));
		sb.append(",\"b\":[").append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom).append("],\"root\":");
		if (!view(sb, root, r, all, 0))
			sb.append("null"); /* nothing of it is visible (a view left out writes nothing) */
		sb.append('}');
		return false;
	}

	/** one View and what is under it; returns false (and writes nothing) for a view left out */
	private static boolean view(StringBuilder sb, View v, Rect clip, boolean all, int depth) {
		if (depth > 120)
			return false;
		boolean shown = v.getVisibility() == View.VISIBLE && v.getAlpha() > 0f && v.getWidth() > 0 && v.getHeight() > 0;
		Rect r = new Rect();
		v.getGlobalVisibleRect(r);
		Rect vis = new Rect(r);
		boolean inside = vis.intersect(clip);
		if (!all && (!shown || !inside))
			return false;
		sb.append("{\"c\":").append(quote(className(v)));
		appendId(sb, v);
		sb.append(",\"b\":[").append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom).append(']');
		if (!shown || !inside)
			sb.append(",\"hidden\":1");
		if (v instanceof TextView) {
			TextView tv = (TextView) v;
			CharSequence t = tv.getText();
			if (t != null && t.length() > 0)
				sb.append(",\"t\":").append(quote(clipText(t)));
			CharSequence h = tv.getHint();
			if (h != null && h.length() > 0)
				sb.append(",\"h\":").append(quote(clipText(h)));
		}
		CharSequence d = v.getContentDescription();
		if (d != null && d.length() > 0)
			sb.append(",\"d\":").append(quote(clipText(d)));
		if (v.isClickable() || v.hasOnClickListeners())
			sb.append(",\"k\":1");
		if (v.isLongClickable())
			sb.append(",\"lk\":1");
		if (!v.isEnabled())
			sb.append(",\"dis\":1");
		if (v.isFocused())
			sb.append(",\"f\":1");
		if (v instanceof Checkable)
			sb.append(",\"ch\":").append(((Checkable) v).isChecked() ? "\"on\"" : "\"off\"");
		if (v.isSelected())
			sb.append(",\"sel\":1");
		if (v instanceof EditText)
			sb.append(",\"ed\":1");
		if (v.canScrollVertically(1) || v.canScrollVertically(-1) || v.canScrollHorizontally(1) || v.canScrollHorizontally(-1))
			sb.append(",\"sc\":1");
		int mark = sb.length();
		sb.append(",\"n\":[");
		boolean any = false;
		if (isComposeView(v))
			any = compose(sb, v, r, vis, all);
		if (v instanceof ViewGroup) {
			ViewGroup g = (ViewGroup) v;
			for (int i = 0; i < g.getChildCount(); i++) {
				int before = sb.length();
				if (any)
					sb.append(',');
				if (view(sb, g.getChildAt(i), vis, all, depth + 1))
					any = true;
				else
					sb.setLength(before);
			}
		}
		if (any)
			sb.append(']');
		else
			sb.setLength(mark);
		sb.append('}');
		return true;
	}

	/* ---------------------------------------------------------------- Compose */

	private static boolean isComposeView(View v) {
		for (Class<?> c = v.getClass(); c != null; c = c.getSuperclass()) {
			if (c.getName().equals("androidx.compose.ui.platform.AndroidComposeView"))
				return true;
		}
		return false;
	}

	/** the Compose view's merged semantics tree (SemanticsOwner.rootSemanticsNode), through reflection:
	 * the app bundles its own Compose, so its classes are not ours to link against */
	private static boolean compose(StringBuilder sb, View v, Rect viewRect, Rect clip, boolean all) {
		try {
			Object owner = call(v, "getSemanticsOwner");
			Object root = call(owner, "getRootSemanticsNode");
			int before = sb.length();
			if (semantics(sb, root, viewRect.left, viewRect.top, clip, all, 0))
				return true;
			sb.setLength(before);
			return false;
		} catch (Throwable t) {
			sb.append("{\"c\":\"compose\",\"error\":").append(quote(String.valueOf(t))).append('}');
			return true;
		}
	}

	private static boolean semantics(StringBuilder sb, Object node, int ox, int oy, Rect clip, boolean all, int depth) throws Exception {
		if (depth > 120)
			return false;
		Object b = call(node, "getBoundsInRoot");
		Rect r = new Rect(ox + Math.round((Float) call(b, "getLeft")), oy + Math.round((Float) call(b, "getTop")),
		                  ox + Math.round((Float) call(b, "getRight")), oy + Math.round((Float) call(b, "getBottom")));
		Rect vis = new Rect(r);
		boolean inside = !r.isEmpty() && vis.intersect(clip);
		StringBuilder props = new StringBuilder();
		boolean invisible = false;
		String role = null;
		Object config = call(node, "getConfig");
		for (Object o : (Iterable<?>) config) {
			Map.Entry<?, ?> e = (Map.Entry<?, ?>) o;
			String key = String.valueOf(call(e.getKey(), "getName"));
			Object val = e.getValue();
			switch (key) {
				case "Text":
					props.append(",\"t\":").append(quote(clipText(joined(val))));
					break;
				case "EditableText":
					props.append(",\"t\":").append(quote(clipText(String.valueOf(val)))).append(",\"ed\":1");
					break;
				case "ContentDescription":
					props.append(",\"d\":").append(quote(clipText(joined(val))));
					break;
				case "TestTag":
					props.append(",\"tag\":").append(quote(String.valueOf(val)));
					break;
				case "Role":
					role = String.valueOf(val);
					break;
				case "OnClick":
					props.append(",\"k\":1");
					break;
				case "OnLongClick":
					props.append(",\"lk\":1");
					break;
				case "Disabled":
					props.append(",\"dis\":1");
					break;
				case "Focused":
					if (Boolean.TRUE.equals(val))
						props.append(",\"f\":1");
					break;
				case "Selected":
					if (Boolean.TRUE.equals(val))
						props.append(",\"sel\":1");
					break;
				case "ToggleableState":
					props.append(",\"ch\":").append(quote(String.valueOf(val).toLowerCase(java.util.Locale.ROOT)));
					break;
				case "StateDescription":
					props.append(",\"state\":").append(quote(clipText(String.valueOf(val))));
					break;
				case "HorizontalScrollAxisRange":
				case "VerticalScrollAxisRange":
				case "ScrollBy":
					if (props.indexOf("\"sc\"") < 0)
						props.append(",\"sc\":1");
					break;
				case "InvisibleToUser":
				case "HideFromAccessibility":
					invisible = true;
					break;
				case "IsDialog":
					props.append(",\"dialog\":1");
					break;
				case "IsPopup":
					props.append(",\"popup\":1");
					break;
				default:
					break;
			}
		}
		if (!all && (!inside || invisible))
			return false;
		sb.append("{\"c\":\"compose\"");
		if (role != null)
			sb.append(",\"r\":").append(quote(role));
		sb.append(",\"b\":[").append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom).append(']');
		if (!inside || invisible)
			sb.append(",\"hidden\":1");
		sb.append(props);
		int mark = sb.length();
		sb.append(",\"n\":[");
		boolean any = false;
		for (Object child : (List<?>) call(node, "getChildren")) {
			int before = sb.length();
			if (any)
				sb.append(',');
			if (semantics(sb, child, ox, oy, vis.isEmpty() ? clip : vis, all, depth + 1))
				any = true;
			else
				sb.setLength(before);
		}
		if (any)
			sb.append(']');
		else
			sb.setLength(mark);
		sb.append('}');
		return true;
	}

	private static String joined(Object val) {
		if (val instanceof List) {
			StringBuilder s = new StringBuilder();
			for (Object o : (List<?>) val) {
				if (s.length() > 0)
					s.append(' ');
				s.append(o);
			}
			return s.toString();
		}
		return String.valueOf(val);
	}

	private static Object call(Object o, String name) throws Exception {
		for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
			try {
				java.lang.reflect.Method m = c.getDeclaredMethod(name);
				m.setAccessible(true);
				return m.invoke(o);
			} catch (NoSuchMethodException e) {
				// up the hierarchy
			}
		}
		java.lang.reflect.Method m = o.getClass().getMethod(name);
		m.setAccessible(true);
		return m.invoke(o);
	}

	/* ---------------------------------------------------------------- helpers */

	/** a framework class by its simple name; an app class (often renamed by R8) with the framework
	 * class it extends, so a driver can tell an a.b.c that is a button from one that is a layout */
	private static boolean library(String n) {
		return n.startsWith("android.") || n.startsWith("androidx.") || n.startsWith("com.google.android.material.");
	}

	/** a library class by its simple name; an app class as Name<LibraryBase>, the base saying what it
	 * is. A shrinker renames library classes bundled with the app too (androidx...bn): a name of
	 * three letters or less is taken as renamed and gets its nearest readable base the same way. */
	private static String className(View v) {
		Class<?> c = v.getClass();
		String n = c.getName();
		if (library(n) && c.getSimpleName().length() > 3)
			return c.getSimpleName();
		String own = library(n) ? c.getSimpleName() : n;
		for (Class<?> s = c.getSuperclass(); s != null; s = s.getSuperclass()) {
			if (library(s.getName()) && s.getSimpleName().length() > 3)
				return own + "<" + s.getSimpleName() + ">";
		}
		return own;
	}

	private static void appendId(StringBuilder sb, View v) {
		if (v.getId() == View.NO_ID)
			return;
		String name;
		try {
			/* looked up before anything is written: an id with no resource entry (View.generateViewId)
			 * throws, and gets its number instead */
			name = v.getResources().getResourceEntryName(v.getId());
		} catch (Exception e) {
			name = null;
		}
		if (name == null)
			name = "0x" + Integer.toHexString(v.getId());
		sb.append(",\"id\":").append(quote(name));
	}

	private static String clipText(CharSequence t) {
		String s = t.toString();
		return s.length() > 300 ? s.substring(0, 300) + "..." : s;
	}

	/** the string value of a top-level "key":"value" in a request line (requests are flat objects) */
	private static String stringField(String json, String key) {
		int i = json.indexOf("\"" + key + "\"");
		if (i < 0)
			return null;
		i = json.indexOf(':', i);
		if (i < 0)
			return null;
		int q = json.indexOf('"', i);
		if (q < 0)
			return null;
		int e = json.indexOf('"', q + 1);
		return e < 0 ? null : json.substring(q + 1, e);
	}

	static String quote(String s) {
		StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			switch (c) {
				case '"': sb.append("\\\""); break;
				case '\\': sb.append("\\\\"); break;
				case '\n': sb.append("\\n"); break;
				case '\r': sb.append("\\r"); break;
				case '\t': sb.append("\\t"); break;
				default:
					if (c < 0x20)
						sb.append(String.format("\\u%04x", (int) c));
					else
						sb.append(c);
			}
		}
		return sb.append('"').toString();
	}
}
