/*
 * Copyright (c) Qualcomm Technologies, Inc. and/or its subsidiaries.
 * SPDX-License-Identifier: BSD-3-Clause-Clear
 */

package com.qualcomm.qti.qtiwifi;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * Represents the current CSI monitoring state as returned by
 * {@link QtiWifiManager#queryCsiCaptureState()}.
 *
 * <p>This is a synchronous, read-only snapshot of the monitoring engine
 * state — equivalent to the {@code queryMonitoringState()} inspector call
 * in the cfrtool layer.  The four possible states mirror the
 * {@code csi_monitoring_state} enum used internally by cfrtool:
 *
 * <pre>
 *   STATE_UNKNOWN  (0) — state cannot be determined; the HAL service is
 *                        unavailable or the netlink handle is not ready.
 *                        This is the zero/default value so that any
 *                        uninitialised response is safely interpreted as
 *                        unknown rather than as a meaningful stopped/running
 *                        state.
 *   STATE_STOPPED  (1) — no active capture session (normal stop, configured
 *                        duration expired, or an explicit stop call was made).
 *   STATE_RUNNING  (2) — driver is actively sending CFR vendor events.
 *   STATE_FAILED   (3) — capture ended due to an error or unexpected
 *                        condition (e.g. driver reported a failure event).
 * </pre>
 */
public class CsiCaptureState implements Parcelable {

    // -----------------------------------------------------------------------
    // State constants  (mirror csi_monitoring_state in cfrtool.h)
    // -----------------------------------------------------------------------

    /**
     * State cannot be determined.
     * Returned when the HAL service is unavailable or the netlink handle has
     * not been initialised.  This is the zero/default value.
     */
    public static final int STATE_UNKNOWN = 0;

    /**
     * No active capture session.
     * Returned when capture has stopped normally (duration expired or an
     * explicit stop call was made).
     */
    public static final int STATE_STOPPED = 1;

    /**
     * Capture is active.
     * Returned when the driver is currently sending CFR vendor events.
     */
    public static final int STATE_RUNNING = 2;

    /**
     * Capture ended due to an error.
     * Returned when capture stopped unexpectedly because of a failure or
     * exceptional condition (e.g. driver reported a failure event).
     */
    public static final int STATE_FAILED  = 3;

    // -----------------------------------------------------------------------
    // Instance field
    // -----------------------------------------------------------------------

    /**
     * Current CSI monitoring state.  One of {@link #STATE_UNKNOWN},
     * {@link #STATE_STOPPED}, {@link #STATE_RUNNING}, or {@link #STATE_FAILED}.
     * Defaults to {@link #STATE_UNKNOWN} (0).
     */
    public int state;

    // -----------------------------------------------------------------------
    // Constructors
    // -----------------------------------------------------------------------

    /** Default constructor — {@code state} is {@link #STATE_UNKNOWN}. */
    public CsiCaptureState() {
    }

    protected CsiCaptureState(Parcel in) {
        state = in.readInt();
    }

    // -----------------------------------------------------------------------
    // Parcelable
    // -----------------------------------------------------------------------

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(state);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<CsiCaptureState> CREATOR = new Creator<CsiCaptureState>() {
        @Override
        public CsiCaptureState createFromParcel(Parcel in) {
            return new CsiCaptureState(in);
        }

        @Override
        public CsiCaptureState[] newArray(int size) {
            return new CsiCaptureState[size];
        }
    };

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /** Returns {@code true} if the state is {@link #STATE_RUNNING}. */
    public boolean isRunning() {
        return state == STATE_RUNNING;
    }

    /** Returns a human-readable name for the current state. */
    private String stateName() {
        switch (state) {
            case STATE_STOPPED: return "STOPPED";
            case STATE_RUNNING: return "RUNNING";
            case STATE_FAILED:  return "FAILED";
            default:            return "UNKNOWN";
        }
    }

    @Override
    public String toString() {
        return "CsiCaptureState{state=" + stateName() + "(" + state + ")}";
    }
}
