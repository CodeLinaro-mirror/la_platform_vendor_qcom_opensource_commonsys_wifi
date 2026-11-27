/*
 * Copyright (c) 2023 Qualcomm Innovation Center, Inc. All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause-Clear
 */

package com.qualcomm.qti.server.qtiwifi;

import vendor.qti.hardware.wifi.wificfr.IWificfr;
import vendor.qti.hardware.wifi.wificfr.CaptureStatusCode;
import vendor.qti.hardware.wifi.wificfr.CaptureStatus;
import vendor.qti.hardware.wifi.wificfr.CsiCaptureConfig;
import vendor.qti.hardware.wifi.wificfr.IWificfrDataCallback;
import com.qualcomm.qti.qtiwifi.CsiCaptureState;
import com.qualcomm.qti.qtiwifi.CsiConfiguration;
import com.qualcomm.qti.qtiwifi.ICsiCallback;
import android.os.IBinder;
import android.os.IBinder.DeathRecipient;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.ServiceSpecificException;
import android.util.Log;
import android.os.ParcelFileDescriptor;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class QtiWifiCsiHalAidlImpl implements IQtiWifiCsiHal {
    private static final String TAG = "QtiWifiCsiHalAidlImpl";
    private static final String HAL_INSTANCE_NAME = IWificfr.DESCRIPTOR + "/default";

    private final Object mLock = new Object();
    private boolean mServiceDeclared = false;

    //  AIDL interface objects
    private IWificfr mIWificfr;
    private final IWificfrDataCallback mIWificfrDataCallback;

    /* Limit on number of registered csi callbacks to track and prevent potential memory leak */
    private static final int NUM_CSI_CALLBACKS_WTF_LIMIT = 20;
    private final HashMap<Integer, ICsiCallback> mRegisteredCsiCallbacks;
    private ByteArrayOutputStream mLargeCfrData;
    private QtiWifiThreadRunner mThreadRunner;
    private final ExecutorService mFileWriterService;
    private WificfrDeathRecipient mWificfrDeathRecipient;
    private class WificfrDeathRecipient implements DeathRecipient {
        @Override
        public void binderDied() {
                synchronized (mLock) {
                    Log.w(TAG, "IWificfr binder died.");
                    wificfrServiceDiedHandler();
                }
        }
    }

    /**
     * Callback for events on IWifiCfr interface.
     */
    private class WificfrDataCallback extends IWificfrDataCallback.Stub {
        @Override
        public void onCfrDataAvailable(byte[] info) {
            Log.i(TAG, "onCfrDataAvailable called");
            mThreadRunner.run(() -> {
                synchronized (mLock) {
                    for (ICsiCallback callback : mRegisteredCsiCallbacks.values()) {
                        try {
                            callback.onCsiUpdate(info);
                        } catch (RemoteException e) {
                            Log.e(TAG, "onCsiUpdate failed for a callback", e);
                        }
                    }
                }
            });
        }

        @Override
        public void onLargeCfrDataAvailable(byte[] info, boolean is_last_report) {
            Log.i(TAG, "onLargeCfrDataAvailable data.size: " + info.length
                  + ", is_last_report: " + is_last_report);
            try {
                if (mLargeCfrData == null) {
                    mLargeCfrData = new ByteArrayOutputStream();
                }
                if (info != null) {
                    mLargeCfrData.write(info);
                }

                if (is_last_report) {
                    final byte[] dataToWrite = mLargeCfrData.toByteArray();
                    final int dataSize = dataToWrite.length;
                    mLargeCfrData = null; // Clear for next capture

                    try {
                        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                        ParcelFileDescriptor readPfd = pipe[0];
                        ParcelFileDescriptor writePfd = pipe[1];

                        // Task 1: Write data using a dedicated thread for blocking I/O
                        mFileWriterService.submit(() -> {
                            try (FileOutputStream fos = new FileOutputStream(
                                    writePfd.getFileDescriptor())) {
                                fos.write(dataToWrite);
                            } catch (IOException e) {
                                Log.e(TAG, "Failed to write large CFR data", e);
                            } finally {
                                try {
                                    writePfd.close();
                                } catch (IOException e) {
                                    Log.e(TAG, "Failed to close write PFD", e);
                                }
                            }
                        });

                        // Task 2: Dispatch the read-end using the non-blocking thread runner
                        mThreadRunner.run(() -> {
                            synchronized (mLock) {
                                for (ICsiCallback cb : mRegisteredCsiCallbacks.values()) {
                                    try {
                                        cb.onLargeCsiData(readPfd);
                                    } catch (RemoteException e) {
                                        Log.e(TAG, "onLargeCsiData failed", e);
                                    }
                                }
                            }
                            try {
                                readPfd.close();
                            } catch (IOException e) {
                                Log.e(TAG, "Failed to close read PFD", e);
                            }
                        });
                    } catch (IOException e) {
                        Log.e(TAG, "Failed to create pipe", e);
                    }
                }
            } catch (IOException e) {
                Log.e(TAG, "Failed to buffer large CFR data", e);
                mLargeCfrData = null; // Reset on error
            }
        }

        @Override
        public void onCsiStopped(int reason) {
            Log.i(TAG, "onCsiStopped called with reason: " + reason);
        }

        @Override
        public String getInterfaceHash() {
            return null;
        }

        @Override
        public int getInterfaceVersion() {
            return -1;
        }
    }

    public QtiWifiCsiHalAidlImpl(QtiWifiThreadRunner threadRunner) {
        mWificfrDeathRecipient = new WificfrDeathRecipient();
        mIWificfrDataCallback = new WificfrDataCallback();
        mRegisteredCsiCallbacks = new HashMap<>();
        mThreadRunner = threadRunner;
        mFileWriterService = Executors.newSingleThreadExecutor();
    }

    /**
     * Checks whether the IHostapdVendor service is declared, and therefore should be available.
     *
     * @return true if the IHostapdVendor service is declared
     */
    public boolean initialize() {
        synchronized (mLock) {
            if (mIWificfr != null) {
                Log.i(TAG, "Service is already initialized, skipping initialize method");
                return true;
            }
            Log.i(TAG, "Checking for IWificfr service.");
            mServiceDeclared = serviceDeclared();

            return getWificfrInstance() && mServiceDeclared;
        }
    }

    /**
     * Wrapper functions to access HAL objects, created to be mockable in unit tests
     */
    protected IWificfr getWificfrMockable() {
        synchronized (mLock) {
            try {
                return IWificfr.Stub.asInterface(
                        ServiceManager.waitForDeclaredService(HAL_INSTANCE_NAME));
            } catch (Exception e) {
                Log.e(TAG, "Unable to get IWificfr service, " + e);
                return null;
            }
        }
    }

    protected IBinder getServiceBinderMockable() {
        synchronized (mLock) {
            if (mIWificfr == null) {
                return null;
            }
            return mIWificfr.asBinder();
        }
    }

    private boolean getWificfrInstance() {
        final String methodStr = "getWificfrInstance";
        if (mIWificfr != null) {
            Log.i(TAG, "Service is already initialized, skipping " + methodStr);
            return true;
        }

        mIWificfr = getWificfrMockable();
        if (mIWificfr == null) {
            Log.e(TAG, "Unable to obtain IWificfr binder.");
            return false;
        }
        Log.i(TAG, "Obtained IWificfr binder.");

        try {
            IBinder serviceBinder = getServiceBinderMockable();
            if (serviceBinder == null) {
                return false;
            }
            serviceBinder.linkToDeath(mWificfrDeathRecipient, 0);
            return true;
        } catch (RemoteException e) {
            handleRemoteException(e, methodStr);
            return false;
        }
    }
    /**
     * Indicates whether the AIDL service is declared
     */
    public static boolean serviceDeclared() {
        return ServiceManager.isDeclared(HAL_INSTANCE_NAME);
    }

    private void wificfrServiceDiedHandler() {
        synchronized (mLock) {
            mIWificfr = null;
        }
        // Attempt to reconnect on a background thread once cfrtool restarts.
        // waitForDeclaredService blocks until the service is available again.
        mFileWriterService.submit(() -> {
            Log.i(TAG, "wificfrServiceDiedHandler: waiting for IWificfr to restart...");
            boolean reconnected = getWificfrInstance();
            Log.i(TAG, "wificfrServiceDiedHandler: reconnect " + (reconnected ? "succeeded" : "failed"));
        });
    }

    private void handleRemoteException(RemoteException e, String methodStr) {
        synchronized (mLock) {
            Log.e(TAG, "IWificfr." + methodStr + " failed with exception" + e);
        }
    }

    private void handleServiceSpecificException(ServiceSpecificException e, String methodStr) {
        synchronized (mLock) {
            Log.e(TAG, "IWificfr." + methodStr + " failed with exception" + e);
        }
    }

    /**
     * Returns false if WifiCfr is null, and logs failure to call methodStr
     */
    private boolean checkWifiCfrAndLogFailure(String methodStr) {
        synchronized (mLock) {
            if (mIWificfr == null) {
                Log.e(TAG, "Can't call " + methodStr + ", IWifiCfr is null");
                return false;
            }
            return true;
        }
    }

    /**
     * Returns true if provided status code is SUCCESS, logs debug message and returns false
     * otherwise
     */
    private boolean checkStatusAndLogFailure(CaptureStatus status,
            String methodStr) {
        synchronized (mLock) {
            if (status.code != CaptureStatusCode.SUCCESS) {
                Log.e(TAG, "IWifiCfr." + methodStr + " failed: " + status.code
                        + ", " + status.debugMessage);
                return false;
            } else {
                Log.d(TAG, "IWifiCfr." + methodStr + " succeeded");
                return true;
            }
        }
    }

    /**
     * register IWifiCfr event callback.
     *
     * @return true on success, false otherwise.
     */
    private boolean registerEventCallback() {
        synchronized (mLock) {
            final String methodStr = "registerEventCallback";
            if (!checkWifiCfrAndLogFailure(methodStr)) return false;

            try {
                mIWificfr.unregisterEventCallback(mIWificfrDataCallback);
                CaptureStatus status = mIWificfr.registerEventCallback(mIWificfrDataCallback);
                return checkStatusAndLogFailure(status, methodStr);
            } catch (RemoteException e) {
                handleRemoteException(e, methodStr);
                return false;
            }
        }
    }

    /**
     * unregister IWifiCfr event callback.
     *
     * @param callback .
     * @return true on success, false otherwise.
     */
    private boolean unregisterEventCallback() {
        synchronized (mLock) {
            final String methodStr = "unregisterEventCallback";
            if (!checkWifiCfrAndLogFailure(methodStr)) return false;

            try {
                CaptureStatus status = mIWificfr.unregisterEventCallback(mIWificfrDataCallback);
                return checkStatusAndLogFailure(status, methodStr);
            } catch (RemoteException e) {
                handleRemoteException(e, methodStr);
                return false;
            }
        }
    }

    public void registerCsiCallback(IBinder binder, ICsiCallback callback,
            int callbackIdentifier) {
        // register for binder death
        IBinder.DeathRecipient dr = new IBinder.DeathRecipient() {
            @Override
            public void binderDied() {
                binder.unlinkToDeath(this, 0);
                mRegisteredCsiCallbacks.remove(callbackIdentifier);
            }
        };

        try {
            binder.linkToDeath(dr, 0);
        } catch (RemoteException e) {
            Log.e(TAG, "Error on linkToDeath - " + e);
            return;
        }

        mRegisteredCsiCallbacks.put(callbackIdentifier, callback);

        if (mRegisteredCsiCallbacks.size() > NUM_CSI_CALLBACKS_WTF_LIMIT) {
            Log.e(TAG, "Too many csi callbacks: " + mRegisteredCsiCallbacks.size());
        }

    }

    public void unregisterCsiCallback(int callbackIdentifier) {
        mRegisteredCsiCallbacks.remove(callbackIdentifier);
    }

    public boolean startCsi() {
       final String methodStr = "startCsi";
       Log.i(TAG, "startCsi Called");

       try {
           if (!registerEventCallback()) {
               Log.e(TAG, "CFR tool is not running, make sure its running");
               return false;
           } else {
               mIWificfr.csiCaptureStart();
               Log.i(TAG, "csiCaptureStart invoked through aidl client");
               return true;
           }
       } catch (RemoteException e) {
           handleRemoteException(e, methodStr);
           return false;
       } catch (ServiceSpecificException e) {
           handleServiceSpecificException(e, methodStr);
           return false;
       }
    }

    /**
     * queryCsiCaptureState() - Synchronously query the current CSI monitoring state.
     *
     * Mirrors the {@code queryMonitoringState()} inspector call in the cfrtool
     * layer.  Maps the HAL {@code isRunning} boolean to the four-state model
     * defined in {@link CsiCaptureState}:
     *
     *   HAL result                  SDK state
     *   ─────────────────────────── ──────────────────────────────────────
     *   mIWificfr == null           STATE_UNKNOWN  (HAL not available)
     *   HAL returns null            STATE_UNKNOWN  (indeterminate)
     *   halState.running == true    STATE_RUNNING  (capture active)
     *   halState.running == false   STATE_STOPPED  (capture not active)
     *   RemoteException             STATE_UNKNOWN  (communication error)
     *
     * Note: STATE_FAILED is not directly reported by the current HAL parcelable
     * (which only carries {@code isRunning}).  It will be set by the async
     * error path (onCsiStopped) in a future extension.
     *
     * @return A {@link CsiCaptureState} with
     *         {@code state} set to one of the STATE_* constants.  Never null.
     */
    public CsiCaptureState queryCsiCaptureState() {
        CsiCaptureState result = new CsiCaptureState();

        synchronized (mLock) {
            if (mIWificfr == null) {
                Log.e(TAG, "queryCsiCaptureState: IWificfr is null");
                result.state = CsiCaptureState.STATE_UNKNOWN;
                return result;
            }
            try {
                int halState = mIWificfr.queryCsiCaptureState();
                if (halState == vendor.qti.hardware.wifi.wificfr.CsiCaptureState.RUNNING) {
                    result.state = CsiCaptureState.STATE_RUNNING;
                } else if (halState == vendor.qti.hardware.wifi.wificfr.CsiCaptureState.STOPPED) {
                    result.state = CsiCaptureState.STATE_STOPPED;
                } else if (halState == vendor.qti.hardware.wifi.wificfr.CsiCaptureState.FAILED) {
                    result.state = CsiCaptureState.STATE_FAILED;
                } else {
                    result.state = CsiCaptureState.STATE_UNKNOWN;
                }
            } catch (RemoteException e) {
                Log.e(TAG, "queryCsiCaptureState failed", e);
                result.state = CsiCaptureState.STATE_UNKNOWN;
            }
        }
        Log.d(TAG, "queryCsiCaptureState: " + result);
        return result;
    }

    public boolean stopCsi() {
       final String methodStr = "stopCsi";
       Log.i(TAG, "stopCsi Called");

       try {
           if (!unregisterEventCallback()) {
               Log.e(TAG, "CFR tool is not running, make sure its running");
               return false;
           } else {
               mIWificfr.csiCaptureStop();
               Log.i(TAG, "csiCaptureStop invoked through aidl client");
               return true;
           }
       } catch (RemoteException e) {
           handleRemoteException(e, methodStr);
           return false;
       } catch (ServiceSpecificException e) {
           handleServiceSpecificException(e, methodStr);
           return false;
       }
    }

    /**
     * Returns the AIDL interface version reported by the cfrtool HAL binder.
     * Returns -1 if the HAL is unavailable or the version cannot be queried.
     */
    public int getAidlVersion() {
        synchronized (mLock) {
            if (mIWificfr == null) {
                Log.e(TAG, "getAidlVersion: IWificfr is null");
                return -1;
            }
            try {
                return mIWificfr.getInterfaceVersion();
            } catch (RemoteException e) {
                Log.e(TAG, "getAidlVersion: RemoteException - " + e);
                return -1;
            }
        }
    }

    /**
     * Sends a CSI_MONITORING sub-command string to cfrtool via the AIDL v3
     * {@code csiMonitoringCommand()} HAL method.
     *
     * <p>Per the IWificfr AIDL contract:
     * <ul>
     *   <li>{@code "config ..."} — callback must be null; cfrtool stores config only.</li>
     *   <li>{@code "control start N"} — callback must not be null; cfrtool registers
     *       it as the active data handler and starts capture.</li>
     *   <li>{@code "control stop N"} — callback must be null; cfrtool stops capture.</li>
     * </ul>
     *
     * @param vendorConfigString Sub-command string without the {@code "CSI_MONITORING "} prefix.
     * @return true on success, false otherwise.
     */
    public boolean sendCsiMonitoringCommand(String vendorConfigString) {
        final String methodStr = "sendCsiMonitoringCommand";
        Log.i(TAG, methodStr + ": " + vendorConfigString);

        synchronized (mLock) {
            if (!checkWifiCfrAndLogFailure(methodStr)) return false;
            try {
                CsiCaptureConfig config = new CsiCaptureConfig();
                config.vendorConfigString = vendorConfigString;

                // Pass the registered data callback only for "control start" commands,
                // as required by the IWificfr AIDL contract. For "config" and
                // "control stop" the callback parameter must be null.
                IWificfrDataCallback halCallback =
                        vendorConfigString.startsWith("control start")
                        ? mIWificfrDataCallback : null;

                // Use the explicit interface name "wlan0" rather than an empty string.
                // The @utf8InCpp ifaceName parameter is read by the native NDK stub;
                // passing "" causes a misaligned read of the subsequent CsiCaptureConfig
                // parcelable in the native layer, resulting in a SIGBUS crash.
                CaptureStatus status = mIWificfr.csiMonitoringCommand(
                        "wlan0", config, halCallback);
                return checkStatusAndLogFailure(status, methodStr);
            } catch (RemoteException e) {
                handleRemoteException(e, methodStr);
                return false;
            } catch (ServiceSpecificException e) {
                handleServiceSpecificException(e, methodStr);
                return false;
            }
        }
    }
}
