/*
 * Copyright (c) 2023 Qualcomm Innovation Center, Inc. All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause-Clear
 */

package com.qualcomm.qti.server.qtiwifi;
import android.annotation.NonNull;
import android.os.IBinder;

import com.qualcomm.qti.qtiwifi.ICsiCallback;

/** Abstraction of Qti Wificsi HAL interface */
interface IQtiWifiCsiHal {
    /**
     * Begin initializing the IQtiWifiCsiHal object. Specific initialization
     * logic differs between the HIDL and AIDL implementations.
     *
     * @return true if the initialization routine was successful
     */
    boolean initialize();

    /**
     * Registers a callback for csi events.
     *
     * @param binder
     * @param callback CsiCallback for the application to receive updates about
     * csi events.
     * @param callbackIdentifier to be used to register callback.
     *
     */
    void registerCsiCallback(@NonNull IBinder binder,
         @NonNull ICsiCallback callback, @NonNull int callbackIdentifier);

    /**
     * unregisters a callback for csi events.
     *
     * @param callbackIdentifier to be used for registered callback.
     *
     */
    void unregisterCsiCallback(int callbackIdentifier);

    /**
     * API to start CSI data collection (legacy path).
     *
     * @return true if CSI capture started successfully, false otherwise.
     */
    boolean startCsi();

    /**
     * Queries the current status of the CSI capture service.
     */
    com.qualcomm.qti.qtiwifi.CsiCaptureState queryCsiCaptureState();

    /**
     * API to stop CSI data collection.
     *
     * @return true if CSI capture stopped successfully, false otherwise.
     */
    boolean stopCsi();

    /**
     * Returns the AIDL interface version of the underlying cfrtool HAL, or
     * {@code -1} if the HAL is HIDL-based or the version cannot be determined.
     *
     * <p>Used by callers to decide whether CSI_MONITORING config/control
     * commands should be routed through cfrtool (version >= 3) or through
     * wpa_supplicant (version < 3 or HIDL).
     */
    int getAidlVersion();

    /**
     * Sends a CSI_MONITORING command string to cfrtool via the AIDL v3
     * {@code csiMonitoringCommand()} HAL method.
     *
     * <p>The {@code vendorConfigString} is forwarded verbatim inside a
     * {@code CsiCaptureConfig} parcelable.  Three sub-command forms are accepted:
     * <ul>
     *   <li>{@code "config <mode> <chanspec> ..."} — stores configuration.</li>
     *   <li>{@code "control start <delaySec>"} — starts capture.</li>
     *   <li>{@code "control stop <delaySec>"} — stops capture.</li>
     * </ul>
     *
     * <p>Only meaningful when {@code getAidlVersion() >= 3}; HIDL implementations
     * return {@code false} immediately.
     *
     * @param vendorConfigString The sub-command string (without the
     *                           {@code "CSI_MONITORING "} prefix).
     * @return true on success, false otherwise.
     */
    boolean sendCsiMonitoringCommand(@NonNull String vendorConfigString);
}
