package com.visteon.cluster.companion

import android.bluetooth.BluetoothAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivityBluetoothFlowTest {

    @Test
    fun `RESULT_OK while Bluetooth is still turning on keeps READY_AFTER_BLUETOOTH and resumes on STATE_ON`() {
        val (stepAfterResult, resumeImmediately) = ConnectBluetoothTransitions.onEnableBluetoothResult(
            currentStep = PendingConnectStep.AWAITING_BLUETOOTH_ENABLE,
            isResultOk = true,
            hasBoundService = true,
            isBluetoothEnabled = false
        )
        assertEquals(PendingConnectStep.READY_AFTER_BLUETOOTH, stepAfterResult)
        assertFalse(resumeImmediately)

        val (stepWhileTurningOn, resumeTurningOn) = ConnectBluetoothTransitions.onBluetoothAdapterStateChanged(
            currentStep = stepAfterResult,
            adapterState = BluetoothAdapter.STATE_TURNING_ON,
            hasBoundService = true,
            isDisconnected = true,
            hasBlePermissions = true,
            isBluetoothEnabled = false
        )
        assertEquals(PendingConnectStep.READY_AFTER_BLUETOOTH, stepWhileTurningOn)
        assertFalse(resumeTurningOn)

        val (stepOnReady, resumeOnStateOn) = ConnectBluetoothTransitions.onBluetoothAdapterStateChanged(
            currentStep = stepWhileTurningOn,
            adapterState = BluetoothAdapter.STATE_ON,
            hasBoundService = true,
            isDisconnected = true,
            hasBlePermissions = true,
            isBluetoothEnabled = true
        )
        assertEquals(PendingConnectStep.READY_TO_RESUME, stepOnReady)
        assertTrue(resumeOnStateOn)
    }

    @Test
    fun `RESULT_OK when Bluetooth is already enabled resumes immediately`() {
        val (nextStep, shouldResume) = ConnectBluetoothTransitions.onEnableBluetoothResult(
            currentStep = PendingConnectStep.AWAITING_BLUETOOTH_ENABLE,
            isResultOk = true,
            hasBoundService = true,
            isBluetoothEnabled = true
        )
        assertEquals(PendingConnectStep.READY_TO_RESUME, nextStep)
        assertTrue(shouldResume)
    }

    @Test
    fun `RESULT_CANCELED while Bluetooth is off clears pending step`() {
        val (nextStep, shouldResume) = ConnectBluetoothTransitions.onEnableBluetoothResult(
            currentStep = PendingConnectStep.AWAITING_BLUETOOTH_ENABLE,
            isResultOk = false,
            hasBoundService = true,
            isBluetoothEnabled = false
        )
        assertEquals(PendingConnectStep.NONE, nextStep)
        assertFalse(shouldResume)
    }

    @Test
    fun `STATE_ON while service not yet bound preserves READY_AFTER_BLUETOOTH and STATE_OFF clears it`() {
        val (stepWithoutService, resumeWithoutService) = ConnectBluetoothTransitions.onBluetoothAdapterStateChanged(
            currentStep = PendingConnectStep.READY_AFTER_BLUETOOTH,
            adapterState = BluetoothAdapter.STATE_ON,
            hasBoundService = false,
            isDisconnected = false,
            hasBlePermissions = true,
            isBluetoothEnabled = true
        )
        assertEquals(PendingConnectStep.READY_AFTER_BLUETOOTH, stepWithoutService)
        assertFalse(resumeWithoutService)

        val (stepAfterOff, resumeAfterOff) = ConnectBluetoothTransitions.onBluetoothAdapterStateChanged(
            currentStep = PendingConnectStep.READY_AFTER_BLUETOOTH,
            adapterState = BluetoothAdapter.STATE_OFF,
            hasBoundService = true,
            isDisconnected = true,
            hasBlePermissions = true,
            isBluetoothEnabled = false
        )
        assertEquals(PendingConnectStep.NONE, stepAfterOff)
        assertFalse(resumeAfterOff)
    }
}
