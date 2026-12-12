/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package android.os.health;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.Context;
import android.os.OutcomeReceiver;
import android.os.PowerMonitor;
import android.os.PowerMonitorReadings;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Provides access to data about how various system resources are used by applications.
 *
 * <p>Ported from AOSP (android15-release). This runtime has no power stats service (no on-device
 * power rail monitors and no modeled energy consumers: the PowerStats HAL does not exist here), so
 * the power monitor API answers exactly as AOSP's SystemHealthManager does when
 * ServiceManager has no {@code Context.POWER_STATS_SERVICE} ({@code mPowerStats == null}): the
 * supported monitors are an empty list, and a request for readings fails with
 * IllegalArgumentException("Unsupported power monitor").
 *
 * <p>The battery stats snapshots (takeUidSnapshot, takeMyUidSnapshot, takeUidSnapshots, and the
 * HealthStats they return) are not ported: no app this runtime runs calls them yet
 * (tools/atl-vm/patches/atl-waze/TODO-real.md in teslalinux).
 */
public class SystemHealthManager {
	private List<PowerMonitor> mPowerMonitorsInfo;
	private final Object mPowerMonitorsLock = new Object();

	public SystemHealthManager() {
	}

	/**
	 * Obtain a SystemHealthManager object for the supplied context.
	 */
	public static SystemHealthManager from(Context context) {
		return (SystemHealthManager)context.getSystemService(Context.SYSTEM_HEALTH_SERVICE);
	}

	/**
	 * Asynchronously retrieves a list of supported PowerMonitors, which include raw ODPM
	 * (on-device power rail monitor) rails and modeled energy consumers. None on this device: the
	 * list is empty, as on an Android device without a power stats service.
	 *
	 * @param executor optional Handler to deliver the callback. If not supplied, the callback
	 *                 may be invoked on an arbitrary thread.
	 * @param onResult callback for the result
	 */
	public void getSupportedPowerMonitors(@Nullable Executor executor,
	                                      @NonNull Consumer<List<PowerMonitor>> onResult) {
		final List<PowerMonitor> result;
		synchronized (mPowerMonitorsLock) {
			if (mPowerMonitorsInfo == null)
				mPowerMonitorsInfo = Collections.emptyList(); /* no power stats service (AOSP: List.of()) */
			result = mPowerMonitorsInfo;
		}
		if (executor != null) {
			executor.execute(() -> onResult.accept(result));
		} else {
			onResult.accept(result);
		}
	}

	/**
	 * Asynchronously retrieves the accumulated power consumption reported by the specified power
	 * monitors. Without a power stats service no monitor is supported, so the result is always
	 * the error AOSP reports then.
	 *
	 * @param powerMonitors power monitors to be retrieved.
	 * @param executor      optional Executor to deliver the callbacks. If not supplied, the
	 *                      callback may be invoked on an arbitrary thread.
	 * @param onResult      callback for the result
	 */
	public void getPowerMonitorReadings(@NonNull List<PowerMonitor> powerMonitors,
	                                    @Nullable Executor executor,
	                                    @NonNull OutcomeReceiver<PowerMonitorReadings, RuntimeException> onResult) {
		IllegalArgumentException error = new IllegalArgumentException("Unsupported power monitor");
		if (executor != null) {
			executor.execute(() -> onResult.onError(error));
		} else {
			onResult.onError(error);
		}
	}
}
