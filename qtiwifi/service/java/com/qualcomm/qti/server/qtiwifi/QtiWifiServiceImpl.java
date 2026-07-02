/* Copyright (c) 2021-2022 Qualcomm Innovation Center, Inc.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted (subject to the limitations in the
 * disclaimer below) provided that the following conditions are met:
 *
 *   * Redistributions of source code must retain the above copyright
 *     notice, this list of conditions and the following disclaimer.
 *
 *   * Redistributions in binary form must reproduce the above
 *     copyright notice, this list of conditions and the following
 *     disclaimer in the documentation and/or other materials provided
 *     with the distribution.
 *
 *   * Neither the name of Qualcomm Innovation Center nor the names of its
 *     contributors may be used to endorse or promote products derived
 *     from this software without specific prior written permission.
 *
 * NO EXPRESS OR IMPLIED LICENSES TO ANY PARTY'S PATENT RIGHTS ARE
 * GRANTED BY THIS LICENSE. THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT
 * HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED
 * WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF
 * MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE
 * GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER
 * IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR
 * OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN
 * IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.qualcomm.qti.server.qtiwifi;

import android.content.Context;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemProperties;
import android.os.RemoteCallbackList;
import android.util.Log;
import android.net.wifi.WifiManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import com.android.internal.util.RingBuffer;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;
import java.util.Date;
import java.text.SimpleDateFormat;
import java.util.Arrays;

import com.qualcomm.qti.qtiwifi.ICsiCallback;
import com.qualcomm.qti.qtiwifi.IQtiInterfaceCallback;
import com.qualcomm.qti.qtiwifi.IQtiWifiManager;
import com.qualcomm.qti.qtiwifi.IVendorEventCallback;
import com.qualcomm.qti.qtiwifi.ThermalData;
import com.qualcomm.qti.qtiwifi.CsiConfiguration;
import com.qualcomm.qti.qtiwifi.CsiCaptureState;
import vendor.qti.hardware.wifi.supplicant.ISupplicantVendor;
import android.content.pm.PackageManager;
import com.qualcomm.qti.server.qtiwifi.util.GeneralUtil;

public final class QtiWifiServiceImpl extends IQtiWifiManager.Stub {
    private static final String TAG = "QtiWifiServiceImpl";
    private static final boolean DBG = true;
    private boolean mServiceStarted = false;
    private WifiManager mWifiManager;

    private final Context mContext;
    private Object mLock = new Object();
    private final IntentFilter mQtiIntentFilter;
    private static final String QTIWIFI_PERMISSION = "com.qualcomm.permission.QTI_WIFI";

    private HandlerThread mHandlerThread = null;
    private Handler mHandler = null;
    private QtiWifiThreadRunner mQtiWifiThreadRunner = null;

    QtiWifiCsiHal mQtiWifiCsiHal;
    QtiWifiHandler mQtiWifiHandler;
    QtiSupplicantStaIfaceHal mQtiSupplicantStaIfaceHal;
    QtiHostapdHal mQtiHostapdHal;
    QtiWifiVendorHal mQtiWifiVendorHal;
    QtiSupplicantStaIfaceAOSPHal mQtiSupplicantStaIfaceAOSPHal;
    QtiSupplicantIface mQtiSupplicantIface;

    private boolean mIsQtiSupplicantHalInitialized = false;
    private boolean mIsQtiHostapdHalInitialized = false;

    private WifiHalListener mHalListener = new WifiHalListenerImpl();

    // Store the last CSI configuration
    private CsiConfiguration mLastCsiConfiguration = null;

    /* Hal vendor event string */
    public static final String THERMAL_EVENT_STR = "CTRL-EVENT-THERMAL-CHANGED";
    public static final Pattern THERMAL_PATTERN =
        Pattern.compile(THERMAL_EVENT_STR + " level=([0-9]+)");

    /* Vendor callbacks */
    private final RemoteCallbackList<IVendorEventCallback> mVendorEventCallbacks;
    private final HashMap<Integer, IVendorEventCallback> mVendorEventCallbacksMap = new HashMap<>();

    public ThermalData getThermalInfo(String ifname) {
        final String kGetThermalCmd = "GET_THERMAL_INFO";
        enforceAccessPermission();
        String reply;
        if (isSupplicantIface(ifname)) {
            reply = mQtiSupplicantStaIfaceHal.doDriverCmd(kGetThermalCmd);
        } else if (isHostapdIface(ifname)) {
            reply = mQtiHostapdHal.doDriverCmd(ifname, kGetThermalCmd);
        } else {
            return null;
        }

        int[] info = new int[2];
        try {
            String[] infoString = reply.split("\\s+");
            info[0] = Integer.parseInt(infoString[0]);
            info[1] = Integer.parseInt(infoString[1]);
        } catch (Exception e) {
            Log.e(TAG, "invalid result for get thermal info");
            return null;
        }
        ThermalData thermalData = new ThermalData();
        thermalData.setTemperature(info[0]);
        thermalData.setThermalLevel(toFrameworkThermalLevel(info[1]));
        return thermalData;
    }

    /**
     * Set TX power limitation in dBm.
     *
     * @param ifname Name of the interface.
     * @param dbm TX power in dBm.
     * @return Results of setTxPower.
     *
     * @throws IllegalArgumentException if ifname is null.
     */
    public boolean setTxPower(String ifname, int dbm) {
        if (ifname == null) {
            throw new IllegalArgumentException("ifname cannot be null");
        }

        //vendor requirement to limit max tx power >= 8dBm.
        if (dbm < 8) {
            Log.e(TAG, "Expecting max tx power limit >= 8 dBm, while actual dBm=" + dbm);
            return false;
        }

        final String kSetTxPowerCmd = "SET_TXPOWER " + dbm;
        String reply;

        Log.v(TAG, "setTxPower: ifname=" + ifname + " TX power=" + dbm);
        if (isSupplicantIface(ifname)) {
            reply = mQtiSupplicantStaIfaceHal.doDriverCmd(kSetTxPowerCmd);
        } else if (isHostapdIface(ifname)) {
            reply = mQtiHostapdHal.doDriverCmd(ifname, kSetTxPowerCmd);
        } else {
            Log.e(TAG, "Invalid ifame:" + ifname);
            return false;
        }

        return setSuccess(reply);
    }

    // Defined to be used by Hal
    public interface WifiHalListener {
        void onThermalChanged(String ifname, int level);
    }

    private int toFrameworkThermalLevel(int original_val) {
        switch (original_val) {
            case 0:
                return ThermalData.THERMAL_INFO_LEVEL_FULL_PERF;
            case 2:
                return ThermalData.THERMAL_INFO_LEVEL_REDUCED_PERF;
            case 4:
                return ThermalData.THERMAL_INFO_LEVEL_TX_OFF;
            case 5:
                return ThermalData.THERMAL_INFO_LEVEL_SHUT_DOWN;
        }
        return ThermalData.THERMAL_INFO_LEVEL_UNKNOWN;
    }

    private class WifiHalListenerImpl implements WifiHalListener {
        int mLastThermalLevel = ThermalData.THERMAL_INFO_LEVEL_UNKNOWN;
        @Override
        public void onThermalChanged(String ifname, int level) {
            synchronized (mVendorEventCallbacks) {
                level = toFrameworkThermalLevel(level);
                // Reduce duplicate Thermal change event report.
                if (level == mLastThermalLevel) {
                    Log.d(TAG, "ignore duplicate report thermal with same level " + level);
                    return;
                }
                mLastThermalLevel = level;
                // Trigger callbacks
                int itemCount = mVendorEventCallbacks.beginBroadcast();
                for (int i = 0; i < itemCount; ++i) {
                    try {
                        mVendorEventCallbacks.getBroadcastItem(i).onThermalChanged(ifname, level);
                    } catch (Exception e) {
                        Log.e(TAG, "onThermalChanged error.");
                    }
                }
                mVendorEventCallbacks.finishBroadcast();
            }
        }
    }

    public QtiWifiServiceImpl(Context context) {
        Log.d(TAG, "QtiWifiServiceImpl ctor");
        mContext = context;

        mQtiIntentFilter = new IntentFilter();
        mQtiIntentFilter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        if (isAutoPlatform()) {
            mQtiIntentFilter.addAction(WifiManager.WIFI_AP_STATE_CHANGED_ACTION);
        }
        mContext.registerReceiver(mQtiReceiver, mQtiIntentFilter);

        mHandlerThread = new HandlerThread("QtiWifiHandlerThread");
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());
        mQtiWifiThreadRunner = new QtiWifiThreadRunner(mHandler);
        mVendorEventCallbacks = new RemoteCallbackList<>();
        mQtiWifiHandler = new QtiWifiHandler();
        mQtiSupplicantIface = new QtiSupplicantIface();
        mQtiWifiCsiHal = new QtiWifiCsiHal(mQtiWifiThreadRunner);
        mQtiWifiVendorHal = new QtiWifiVendorHal(mQtiWifiHandler);
        mQtiSupplicantStaIfaceHal = new QtiSupplicantStaIfaceHal(mQtiSupplicantIface);
        mQtiSupplicantStaIfaceAOSPHal = new QtiSupplicantStaIfaceAOSPHal(mQtiSupplicantIface, mQtiWifiHandler);
        mQtiHostapdHal = new QtiHostapdHal();

        mWifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (isAutoPlatform() && mWifiManager.isWifiApEnabled()) {
            Log.d(TAG, "isWifiApEnabled true");
            checkAndInitHostapdVendorHal();
            mIsQtiHostapdHalInitialized = true;
        }
        if (mWifiManager.isWifiEnabled()) {
            Log.d(TAG, "isWifiEnabled true");
            if (!isAutoPlatform()) {
                checkAndInitCfrHal();
            }
            checkAndInitSupplicantStaIfaceHal();
            checkAndInitQtiVendorHal();
            checkAndInitSupplicantStaIfaceCallback();
            mIsQtiSupplicantHalInitialized = true;
        }
    }

    protected void destroyService() {
        Log.d(TAG, "destroyService()");
        mServiceStarted = false;
    }

    public void checkAndInitHostapdVendorHal() {
        Log.i(TAG, "checkAndInitHostapdVendorHal");
        mQtiHostapdHal.initialize();
        mQtiHostapdHal.registerWifiHalListener(mHalListener);
    }

    public void checkAndInitSupplicantStaIfaceCallback() {
        Log.i(TAG, "checkAndInitSupplicantStaIfaceCallback");
        mQtiSupplicantStaIfaceAOSPHal.initialize();
        if (!mQtiSupplicantStaIfaceAOSPHal.setupIface("wlan0")) {
            Log.e(TAG, "Failed to setup iface in supplicant on wlan0");
        }
    }

    public void checkAndInitQtiVendorHal() {
        Log.i(TAG, "checkAndInitQtiVendorHal");
        mQtiWifiVendorHal.initialize();
    }

    public void checkAndInitCfrHal() {
        Log.i(TAG, "checkAndInitCfrHal");
        boolean ok = mQtiWifiCsiHal.initialize();
    }

    public void checkAndInitSupplicantStaIfaceHal() {
        Log.i(TAG, "checkAndInitSupplicantStaIfaceHal");
        if (!mQtiSupplicantStaIfaceHal.isInitializationStarted())
            mQtiSupplicantStaIfaceHal.initialize();
        if (!mQtiSupplicantStaIfaceHal.setupVendorIface("wlan0")) {
            Log.e(TAG, "Failed to setup iface in supplicant on wlan0");
            return;
        }
        mQtiSupplicantStaIfaceHal.registerWifiHalListener(mHalListener);
    }

    private final BroadcastReceiver mQtiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                 int state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN);
                 if ((state == WifiManager.WIFI_STATE_ENABLED) && !mIsQtiSupplicantHalInitialized) {
                     Log.i(TAG, "Didn't iniltailze the supplicant hals, now initializing");
                     checkAndInitCfrHal();
                     checkAndInitSupplicantStaIfaceHal();
                     checkAndInitQtiVendorHal();
                     checkAndInitSupplicantStaIfaceCallback();
                     mIsQtiSupplicantHalInitialized = true;
                 } else if (state == WifiManager.WIFI_STATE_DISABLED) {
                     Log.i(TAG, "received wifi disabled");
                     mIsQtiSupplicantHalInitialized = false;
                 }
            } else if (isAutoPlatform() && WifiManager.WIFI_AP_STATE_CHANGED_ACTION.equals(action)) {
                int state = intent.getIntExtra(WifiManager.EXTRA_WIFI_AP_STATE, WifiManager.WIFI_AP_STATE_FAILED);
                if ((state == WifiManager.WIFI_AP_STATE_ENABLED) && !mIsQtiHostapdHalInitialized) {
                    Log.i(TAG, "Didn't initialize hostapd hal, now initializing");
                    checkAndInitHostapdVendorHal();
                    mIsQtiHostapdHalInitialized = true;
                } else if (state == WifiManager.WIFI_AP_STATE_DISABLED) {
                    Log.i(TAG, "received ap disabled");
                    mIsQtiHostapdHalInitialized = false;
                }
            }
        }
    };

    private String[] listHostapdVendorInterfaces() {
        if (!mIsQtiHostapdHalInitialized) {
            return null;
        }
        return mQtiWifiThreadRunner.call(() ->
            mQtiHostapdHal.listVendorInterfaces(), null);
    }

    private String[] listSupplicantVendorInterfaces() {
        if (!mIsQtiSupplicantHalInitialized) {
            return null;
        }
        return mQtiWifiThreadRunner.call(() ->
            mQtiSupplicantStaIfaceHal.listVendorInterfaces(), null);
    }

    public boolean isSupplicantIface(String ifname) {
        String[] ifnames = listSupplicantVendorInterfaces();
        if (ifnames != null && Arrays.asList(ifnames).contains(ifname)) {
           return true;
        }
        return false;
    }

    public boolean isHostapdIface(String ifname) {
        String[] ifnames = listHostapdVendorInterfaces();
        if (ifnames != null && Arrays.asList(ifnames).contains(ifname)) {
           return true;
        }
        return false;
    }

    public void registerVendorEventCallback(IVendorEventCallback callback,
            int callbackIdentifier) {
        // verify arguments
        if (callback == null) {
            throw new IllegalArgumentException("Callback must not be null");
        }
        enforceAccessPermission();
        if (DBG) {
            Log.i(TAG, "registerVendorEventCallback uid=%" + Binder.getCallingUid());
        }
        synchronized(mVendorEventCallbacks) {
            mVendorEventCallbacks.register(callback);
            mVendorEventCallbacksMap.put(callbackIdentifier, callback);
        }
    }

    public void unregisterVendorEventCallback(int callbackIdentifier) {
        if (DBG) {
            Log.i(TAG, "registerVendorEventCallback uid=%" + Binder.getCallingUid());
        }
        enforceAccessPermission();
        synchronized(mVendorEventCallbacks) {
            IVendorEventCallback callback = mVendorEventCallbacksMap.get(callbackIdentifier);
            mVendorEventCallbacks.unregister(callback);
            mVendorEventCallbacksMap.remove(callbackIdentifier);
        }
    }

    public List<String> getAvailableInterfaces() {
        enforceAccessPermission();
        List<String> ifaces = new ArrayList<String>();

        String[] hapdIfaces = listHostapdVendorInterfaces();
        if (hapdIfaces != null && hapdIfaces.length > 0) {
            ifaces.addAll(Arrays.asList(hapdIfaces));
        }

        String[] suppIfaces = listSupplicantVendorInterfaces();
        if (suppIfaces != null && suppIfaces.length > 0) {
            ifaces.addAll(Arrays.asList(suppIfaces));
        }
        return ifaces;
    }

    public boolean isAutoPlatform() {
        if (ISupplicantVendor.VERSION == 2) {
            return true;
        }
        return false;
    }

    private boolean setSuccess(String reply) {
        if (reply != null && reply.contains("OK")) {
            return true;
        }
        return false;
    }

   @Override
    public void registerCsiCallback(IBinder binder, ICsiCallback callback,
            int callbackIdentifier) {
        enforceQtiWifiPermission();
        // verify arguments
        if (binder == null) {
            throw new IllegalArgumentException("Binder must not be null");
        }
        if (callback == null) {
            throw new IllegalArgumentException("Callback must not be null");
        }
        enforceAccessPermission();
        if (DBG) {
            Log.i(TAG, "registerCsiCallback uid=%" + Binder.getCallingUid());
        }
        mQtiWifiThreadRunner.run(() ->
            mQtiWifiCsiHal.registerCsiCallback(binder, callback, callbackIdentifier));
    }

    @Override
    public void unregisterCsiCallback(int callbackIdentifier) {
        enforceQtiWifiPermission();
        enforceAccessPermission();
        if (DBG) {
            Log.i(TAG, "unregisterCsiCallback uid=%" + Binder.getCallingUid());
        }
        mQtiWifiThreadRunner.run(() ->
            mQtiWifiCsiHal.unregisterCsiCallback(callbackIdentifier));
    }

    /**
     * see {@link com.qualcomm.qti.qtiwifi.QtiWifiManager#startCsi}
     */
    @Override
    public boolean startCsi() {
        enforceQtiWifiPermission();
        enforceChangePermission();
        Log.i(TAG, "startCsi");
        boolean ok = mQtiWifiThreadRunner.call(() -> mQtiWifiCsiHal.startCsi(), false);
        if (ok) {
            mQtiWifiThreadRunner.run(() -> mQtiSupplicantStaIfaceHal.doDriverCmd(
                                    "CSI start 0"));
        }
        return ok;
    }

    /**
     * see {@link com.qualcomm.qti.qtiwifi.QtiWifiManager#stopCsi}
     */
    @Override
    public boolean stopCsi() {
        enforceQtiWifiPermission();
        enforceChangePermission();
        Log.i(TAG, "stopCsi");
        mQtiWifiThreadRunner.run(() -> mQtiSupplicantStaIfaceHal.doDriverCmd(
                                "CSI stop"));
        return mQtiWifiThreadRunner.call(() -> mQtiWifiCsiHal.stopCsi(), false);
    }

    /**
     * see {@link com.qualcomm.qti.qtiwifi.QtiWifiManager#scheduleCsiStart}
     *
     * <p>Routing logic (requirement 2):
     * <ul>
     *   <li>If cfrtool AIDL version >= 3: send "control start" via
     *       {@code csiMonitoringCommand()} only — it handles callback registration
     *       and capture start internally. Do NOT call {@code startCsi()} first.</li>
     *   <li>Otherwise: call {@code startCsi()} (registerEventCallback +
     *       csiCaptureStart) then send the wpa_supplicant driver command.</li>
     * </ul>
     */
    @Override
    public boolean scheduleCsiStart(int delaySeconds) {
        enforceQtiWifiPermission();
        enforceChangePermission();
        Log.i(TAG, "scheduleCsiStart: " + delaySeconds);
        if (mQtiWifiCsiHal.isCsiMonitoringViaCfrToolSupported()) {
            Log.i(TAG, "scheduleCsiStart: routing through cfrtool (AIDL v"
                    + mQtiWifiCsiHal.getAidlVersion() + ")");
            String cmd = "control start " + delaySeconds;
            return mQtiWifiThreadRunner.call(() ->
                    mQtiWifiCsiHal.sendCsiMonitoringCommand(cmd), false);
        } else {
            Log.i(TAG, "scheduleCsiStart: routing through wpa_supplicant");
            boolean ok = mQtiWifiThreadRunner.call(() -> mQtiWifiCsiHal.startCsi(), false);
            if (ok) {
                String command = "CSI_MONITORING control start " + delaySeconds;
                mQtiWifiThreadRunner.run(() -> mQtiSupplicantStaIfaceHal.doDriverCmd(command));
            }
            return ok;
        }
    }

    /**
     * see {@link com.qualcomm.qti.qtiwifi.QtiWifiManager#scheduleCsiStop}
     *
     * <p>Routing logic (requirement 2):
     * <ul>
     *   <li>If cfrtool AIDL version >= 3: send "control stop" via
     *       {@code csiMonitoringCommand()} only — it handles callback unregistration
     *       and capture stop internally. Do NOT call {@code stopCsi()} after.</li>
     *   <li>Otherwise: send the wpa_supplicant driver command then call
     *       {@code stopCsi()} (unregisterEventCallback + csiCaptureStop).</li>
     * </ul>
     */
    @Override
    public boolean scheduleCsiStop(int delaySeconds) {
        enforceQtiWifiPermission();
        enforceChangePermission();
        Log.i(TAG, "scheduleCsiStop: " + delaySeconds);
        if (mQtiWifiCsiHal.isCsiMonitoringViaCfrToolSupported()) {
            Log.i(TAG, "scheduleCsiStop: routing through cfrtool (AIDL v"
                    + mQtiWifiCsiHal.getAidlVersion() + ")");
            String cmd = "control stop " + delaySeconds;
            return mQtiWifiThreadRunner.call(() ->
                    mQtiWifiCsiHal.sendCsiMonitoringCommand(cmd), false);
        } else {
            Log.i(TAG, "scheduleCsiStop: routing through wpa_supplicant");
            String command = "CSI_MONITORING control stop " + delaySeconds;
            mQtiWifiThreadRunner.run(() -> mQtiSupplicantStaIfaceHal.doDriverCmd(command));
            return mQtiWifiThreadRunner.call(() -> mQtiWifiCsiHal.stopCsi(), false);
        }
    }

    /**
     * see {@link com.qualcomm.qti.qtiwifi.QtiWifiManager#setCsiConfiguration}
     *
     * <p>Routing logic (requirement 2):
     * <ul>
     *   <li>If cfrtool AIDL version >= 3: send "config ..." via
     *       {@code csiMonitoringCommand()} on the cfrtool HAL.</li>
     *   <li>Otherwise: fall back to wpa_supplicant driver command.</li>
     * </ul>
     */
    @Override
    public boolean setCsiConfiguration(CsiConfiguration config) {
        enforceQtiWifiPermission();
        enforceChangePermission();
        Log.i(TAG, "setCsiConfiguration: " + config.toString());
        mLastCsiConfiguration = config;
        if (mQtiWifiCsiHal.isCsiMonitoringViaCfrToolSupported()) {
            Log.i(TAG, "setCsiConfiguration: routing through cfrtool (AIDL v"
                    + mQtiWifiCsiHal.getAidlVersion() + ")");
            // Strip the "CSI_MONITORING " prefix — cfrtool expects only the
            // sub-command portion: "config <mode> <chanspec> ..."
            String driverCmd = config.getDriverCommand();
            String vendorConfigString = driverCmd.startsWith("CSI_MONITORING ")
                    ? driverCmd.substring("CSI_MONITORING ".length())
                    : driverCmd;
            return mQtiWifiThreadRunner.call(() ->
                    mQtiWifiCsiHal.sendCsiMonitoringCommand(vendorConfigString), false);
        } else {
            Log.i(TAG, "setCsiConfiguration: routing through wpa_supplicant");
            String reply = mQtiWifiThreadRunner.call(() ->
                    mQtiSupplicantStaIfaceHal.doDriverCmd(config.getDriverCommand()), null);
            return reply != null && reply.contains("OK");
        }
    }

    /**
     * see {@link com.qualcomm.qti.qtiwifi.QtiWifiManager#getCsiConfiguration}
     */
    @Override
    public CsiConfiguration getCsiConfiguration() {
        enforceQtiWifiPermission();
        enforceAccessPermission();
        Log.i(TAG, "getCsiConfiguration: returning " + (mLastCsiConfiguration != null ? "saved config" : "null"));
        return mLastCsiConfiguration;
    }

    /**
     * Queries the current status of the CSI capture service.
     */
    @Override
    public CsiCaptureState queryCsiCaptureState() {
        enforceQtiWifiPermission();
        enforceAccessPermission();
        Log.i(TAG, "queryCsiCaptureState");
        return mQtiWifiThreadRunner.call(() -> mQtiWifiCsiHal.queryCsiCaptureState(), null);
    }

    private void enforceAccessPermission() {
        mContext.enforceCallingOrSelfPermission(
            android.Manifest.permission.ACCESS_WIFI_STATE, TAG);
    }

    private void enforceChangePermission() {
        mContext.enforceCallingOrSelfPermission(
            android.Manifest.permission.CHANGE_WIFI_STATE, TAG);
    }

    private void enforceQtiWifiPermission() {
        if (mContext.checkCallingPermission(QTIWIFI_PERMISSION) !=
                    PackageManager.PERMISSION_GRANTED) {
                throw new SecurityException("Requires com.qualcomm.permission.QTI_WIFI permission");
        }
    }

    @Override
    public String getBssInfo()
    {
        enforceQtiWifiPermission();
        return mQtiSupplicantStaIfaceHal.doDriverCmd("GETBSSINFO");
    }

    @Override
    public String getStatsBssInfo(byte[] addr)
    {
        enforceQtiWifiPermission();
        String command = "GETSTATSBSSINFO";
        if (addr != null) {
            String macAddr = GeneralUtil.macAddressFromByteArray(addr);
            command +=  " " + macAddr;
        }
        return mQtiSupplicantStaIfaceHal.doDriverCmd(command);
    }

    @Override
    public void registerCallback(IBinder binder, IQtiInterfaceCallback callback,
            int callbackIdentifier) {
        enforceQtiWifiPermission();
        // verify arguments
        if (binder == null) {
            throw new IllegalArgumentException("Binder must not be null");
        }
        if (callback == null) {
            throw new IllegalArgumentException("Callback must not be null");
        }
        enforceAccessPermission();
        if (DBG) {
            Log.i(TAG, "registerCallback uid=%" + Binder.getCallingUid());
        }
        mQtiWifiHandler.registerCallback(binder, callback, callbackIdentifier);
    }

    @Override
    public void unregisterCallback(int callbackIdentifier) {
        enforceQtiWifiPermission();
        enforceAccessPermission();
        if (DBG) {
            Log.i(TAG, "unregisterCallback uid=%" + Binder.getCallingUid());
        }
        mQtiWifiHandler.unregisterCallback(callbackIdentifier);
    }

}
