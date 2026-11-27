/*
 * Copyright (C) 2017 The Android Open Source Project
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
 *
 * Changes from Qualcomm Innovation Center are provided under the following license:
 * Copyright (c) 2021-2023 Qualcomm Innovation Center, Inc. All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause-Clear
 */

package com.qualcomm.qti.server.qtiwifi;

import android.os.IBinder;
import android.util.Log;

import com.qualcomm.qti.qtiwifi.ICsiCallback;

public class QtiWifiCsiHal {
    private static final String TAG = "QtiWifiCsiHal";

    /**
     * Minimum cfrtool AIDL interface version that supports CSI_MONITORING
     * config/control commands natively (without going through wpa_supplicant).
     */
    public static final int MIN_AIDL_VERSION_FOR_CSI_MONITORING = 3;

    private final Object mLock = new Object();

    private IQtiWifiCsiHal mQtiWifiCsiHal;

    public QtiWifiCsiHal(QtiWifiThreadRunner threadRunner) {
        mQtiWifiCsiHal = createWifiCsiHalMockable(threadRunner);
        if (mQtiWifiCsiHal == null) {
            Log.e(TAG, "Failed to get internal IQtiWifiCsiHal instance.");
        }
    }

    /**
     * Registers a service notification for the IWifiCfr service, which triggers intialization of
     * the IWifiCfr
     * @return true if the service notification was successfully registered
     */
    public boolean initialize() {
        synchronized (mLock) {
            if (mQtiWifiCsiHal == null) {
                Log.e(TAG, "Internal IQtiWifiCsiHal instance does not exist.");
                return false;
            }
            if (!mQtiWifiCsiHal.initialize()) {
                Log.e(TAG, "Failed to init IQtiWifiCsiHal, stopping startup.");
                return false;
            }
            return true;
        }
    }

    private IQtiWifiCsiHal createWifiCsiHalMockable(QtiWifiThreadRunner threadRunner) {
        synchronized (mLock) {
            if (QtiWifiCsiHalHidlImpl.serviceDeclared()) {
                Log.i(TAG, "Initializing QtiWifiCsiHalHidlImpl using HIDL implementation.");
                return new QtiWifiCsiHalHidlImpl(threadRunner);
            } else if (QtiWifiCsiHalAidlImpl.serviceDeclared()) {
                Log.i(TAG, "Initializing QtiWifiCsiHalHidlImpl using AIDL implementation.");
                return new QtiWifiCsiHalAidlImpl(threadRunner);
            }
            Log.e(TAG, "No HIDL or AIDL service available for QtiWifiCsiHal.");
            return null;
        }
    }

    public void registerCsiCallback(IBinder binder, ICsiCallback callback,
            int callbackIdentifier) {
        if (mQtiWifiCsiHal == null) {
            Log.e(TAG, "Internal IQtiWifiCsiHal instance does not exist.");
            return;
        }
        mQtiWifiCsiHal.registerCsiCallback(binder, callback, callbackIdentifier);
    }

    public void unregisterCsiCallback(int callbackIdentifier) {
        if (mQtiWifiCsiHal == null) {
            Log.e(TAG, "Internal IQtiWifiCsiHal instance does not exist.");
            return;
        }
        mQtiWifiCsiHal.unregisterCsiCallback(callbackIdentifier);
    }

    public boolean startCsi() {
        if (mQtiWifiCsiHal == null) {
            Log.e(TAG, "Internal IQtiWifiCsiHal instance does not exist.");
            return false;
        }
        return mQtiWifiCsiHal.startCsi();
    }

    public com.qualcomm.qti.qtiwifi.CsiCaptureState queryCsiCaptureState() {
        if (mQtiWifiCsiHal == null) {
            Log.e(TAG, "Internal IQtiWifiCsiHal instance does not exist.");
            return new com.qualcomm.qti.qtiwifi.CsiCaptureState();
        }
        return mQtiWifiCsiHal.queryCsiCaptureState();
    }

    public boolean stopCsi() {
        if (mQtiWifiCsiHal == null) {
            Log.e(TAG, "Internal IQtiWifiCsiHal instance does not exist.");
            return false;
        }
        return mQtiWifiCsiHal.stopCsi();
    }

    /**
     * Returns the AIDL interface version of the underlying cfrtool HAL.
     * Returns -1 for HIDL-based HAL or when the version cannot be determined.
     *
     * <p>Use {@link #isCsiMonitoringViaCfrToolSupported()} as a convenience
     * check instead of comparing the raw version number directly.
     */
    public int getAidlVersion() {
        if (mQtiWifiCsiHal == null) {
            Log.e(TAG, "getAidlVersion: Internal IQtiWifiCsiHal instance does not exist.");
            return -1;
        }
        return mQtiWifiCsiHal.getAidlVersion();
    }

    /**
     * Returns {@code true} when the cfrtool HAL supports native CSI_MONITORING
     * config/control commands (i.e. AIDL version >= {@value #MIN_AIDL_VERSION_FOR_CSI_MONITORING}).
     *
     * <p>When this returns {@code true}, {@link #csiMonitoringCommand} should be
     * used instead of routing the commands through wpa_supplicant.
     */
    public boolean isCsiMonitoringViaCfrToolSupported() {
        int version = getAidlVersion();
        boolean supported = (version >= MIN_AIDL_VERSION_FOR_CSI_MONITORING);
        Log.d(TAG, "isCsiMonitoringViaCfrToolSupported: version=" + version
                + ", supported=" + supported);
        return supported;
    }

    /**
     * Sends a CSI_MONITORING sub-command string to cfrtool via the AIDL v3
     * {@code csiMonitoringCommand()} HAL method.
     *
     * <p>Only meaningful when {@link #isCsiMonitoringViaCfrToolSupported()} is
     * {@code true}; the HIDL implementation returns {@code false} immediately.
     *
     * @param vendorConfigString Sub-command string (without the
     *   {@code "CSI_MONITORING "} prefix), e.g. {@code "config 0 0x2A1041 ..."},
     *   {@code "control start 0"}, {@code "control stop 0"}.
     * @return true on success, false otherwise.
     */
    public boolean sendCsiMonitoringCommand(String vendorConfigString) {
        if (mQtiWifiCsiHal == null) {
            Log.e(TAG, "sendCsiMonitoringCommand: Internal IQtiWifiCsiHal instance does not exist.");
            return false;
        }
        return mQtiWifiCsiHal.sendCsiMonitoringCommand(vendorConfigString);
    }

}
