package android.atl.carhost;

import android.content.Context;
import android.graphics.drawable.Drawable;
import org.json.JSONObject;

/**
 * The app's own settings, for a car head unit that shows all of them (the car page's settings
 * screen), not only the few its car templates reach.
 *
 * <p>Android has no API through which an app hands its settings to its host: an app's settings are
 * its own screens. An app adapter supplies them instead: a subclass of this class, loaded from the
 * app's class loader (ATL_APP_SETTINGS_PROVIDER names it; teslalinux's launcher puts its jar in
 * front of the app's classes with ATL_APP_CLASS_OVERRIDES), builds the app's own settings model
 * in the app's process and reports it as a tree of nodes, and applies the driver's changes through
 * the app's own handlers, so the app saves and uses each one as when the user changes it on its
 * phone screens. {@link ATLAppSettings} serves it on the car app channel
 * (docs: teslalinux docs/UPSTREAM-NOTES.md, "The app's whole settings tree").
 *
 * <p>Every method runs on the app's main thread (the app's settings model lives there: its
 * LiveData, lifecycles and main-dispatcher coroutines). A method that throws is reported to the
 * renderer as a failure; {@link Refused} carries the app's own reason.
 */
public abstract class ATLAppSettingsProvider {
	/** What the host offers the provider. */
	public interface Host {
		/** the app's context */
		Context context();

		/**
		 * The id a node refers to an image by: the drawable rendered to PNG at {@code sizePx}
		 * pixels (its longer side; the drawable's own aspect kept) and sent to the renderers once.
		 * {@code key} names what it shows (a resource entry name and the night flag), the same image
		 * keeping its id. Returns 0 when the drawable cannot be drawn.
		 */
		int icon(Drawable drawable, String key, int sizePx);

		/** The tree may have changed (the app changed a setting itself): the host reads it again. */
		void changed();

		/** The login flow's state changed: the host reads {@link #loginState} again. */
		void loginChanged();

		/** whether the car is in night mode (the night drawables are the ones to send) */
		boolean night();
	}

	/** A change the app did not take, with its reason in the app's words when it gave one. */
	public static class Refused extends Exception {
		public Refused(String reason) {
			super(reason);
		}
	}

	protected Host host;

	final void attach(Host host) {
		this.host = host;
	}

	/**
	 * Whether this app version can be served: the provider's checks of the app's code. False makes
	 * the host answer every renderer that the tree is not available ("unsupported").
	 */
	public abstract boolean supported();

	/**
	 * The whole tree as the channel's NODE JSON (the root node with its children), as the app
	 * shows it now: only visible nodes, icons as ids from {@link Host#icon}.
	 */
	public abstract JSONObject tree() throws Exception;

	/**
	 * Applies a renderer's change to the node at {@code path}: the settingsChange message (its
	 * "checked", "option", "value", "text" or "activate"). Throws {@link Refused} when the app
	 * does not take it.
	 */
	public abstract void apply(String path, JSONObject change) throws Exception;

	/** No renderer shows the settings any more: the provider may release what it built. */
	public void close() {
	}

	/**
	 * The app's login flow: an appLogin message from a renderer ("start", "email", "code", ...).
	 * Returns false when the app has no login flow the provider can run (the host then answers
	 * that login is not available).
	 */
	public boolean login(JSONObject op) throws Exception {
		return false;
	}

	/** The login flow's state as the channel's appLogin message (without "type"), or null for none. */
	public JSONObject loginState() {
		return null;
	}
}
