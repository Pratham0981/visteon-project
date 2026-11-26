package com.visteon.cluster.companion.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.Handler
import java.util.ArrayDeque
import java.util.UUID

/**
 * Serializes BluetoothGatt operations so at most one read, write, or CCCD write
 * is in flight at any instant, matching Android's single-in-flight GATT contract.
 */
class BleGattQueue(
    private val handler: Handler,
    private val onLog: (String) -> Unit
) {
    enum class OpKind {
        READ_CHAR,
        WRITE_CHAR,
        WRITE_DESC
    }

    sealed class Operation(
        val kind: OpKind,
        val targetUuid: UUID,
        val coalesceKey: String? = null
    ) {
        class ReadCharacteristic(
            val characteristic: BluetoothGattCharacteristic
        ) : Operation(OpKind.READ_CHAR, characteristic.uuid)

        class WriteCharacteristic(
            val characteristic: BluetoothGattCharacteristic,
            val payload: ByteArray,
            val writeType: Int,
            coalesceKey: String? = null,
            val label: String = "write",
            val tag: Any? = null
        ) : Operation(OpKind.WRITE_CHAR, characteristic.uuid, coalesceKey)

        class WriteDescriptor(
            val descriptor: BluetoothGattDescriptor,
            val payload: ByteArray,
            val label: String = "cccd"
        ) : Operation(OpKind.WRITE_DESC, descriptor.characteristic.uuid)

        fun matches(opKind: OpKind, uuid: UUID): Boolean =
            kind == opKind && targetUuid == uuid
    }

    private val pending = ArrayDeque<Operation>()
    private var inFlight: Operation? = null
    private var activeGatt: BluetoothGatt? = null
    private var lastDispatchStatus: Int? = null

    private val timeoutRunnable = Runnable {
        val timedOut = inFlight ?: return@Runnable
        inFlight = null
        onLog("GATT operation timed out (${describe(timedOut)}); advancing queue")
        drainNext()
    }

    fun attachGatt(gatt: BluetoothGatt?) {
        clear()
        activeGatt = gatt
    }

    fun enqueue(op: Operation) {
        if (op.coalesceKey != null && pending.isNotEmpty()) {
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().coalesceKey == op.coalesceKey) {
                    iterator.remove()
                }
            }
        }
        pending.addLast(op)
        drainNext()
    }

    fun onOperationCompleted(kind: OpKind, uuid: UUID): Operation? {
        val current = inFlight
        if (current == null || !current.matches(kind, uuid)) {
            onLog("Ignoring unmatched GATT callback ($kind ${uuid.toString().take(8)})")
            return null
        }
        handler.removeCallbacks(timeoutRunnable)
        inFlight = null
        drainNext()
        return current
    }

    fun clear() {
        handler.removeCallbacks(timeoutRunnable)
        pending.clear()
        inFlight = null
    }

    @SuppressLint("MissingPermission")
    private fun drainNext() {
        val gatt = activeGatt ?: return
        if (inFlight != null || pending.isEmpty()) {
            return
        }

        val next = pending.removeFirst()
        inFlight = next
        handler.postDelayed(timeoutRunnable, BleConstants.GATT_OP_TIMEOUT_MS)

        val dispatched = try {
            dispatchOperation(gatt, next)
        } catch (sec: SecurityException) {
            onLog("GATT security error on ${describe(next)}: ${sec.message}")
            false
        }

        if (!dispatched) {
            handler.removeCallbacks(timeoutRunnable)
            inFlight = null
            val statusSuffix = lastDispatchStatus?.let { " (status=$it)" } ?: ""
            onLog("Failed to start GATT ${describe(next)}$statusSuffix")
            drainNext()
        }
    }

    @SuppressLint("MissingPermission")
    private fun dispatchOperation(gatt: BluetoothGatt, op: Operation): Boolean {
        lastDispatchStatus = null
        return when (op) {
            is Operation.ReadCharacteristic -> gatt.readCharacteristic(op.characteristic)

            is Operation.WriteCharacteristic -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val status = gatt.writeCharacteristic(op.characteristic, op.payload, op.writeType)
                    lastDispatchStatus = status
                    status == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    op.characteristic.value = op.payload
                    op.characteristic.writeType = op.writeType
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(op.characteristic)
                }
            }

            is Operation.WriteDescriptor -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val status = gatt.writeDescriptor(op.descriptor, op.payload)
                    lastDispatchStatus = status
                    status == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    op.descriptor.value = op.payload
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(op.descriptor)
                }
            }
        }
    }

    private fun describe(op: Operation): String = when (op) {
        is Operation.ReadCharacteristic -> "read(${op.characteristic.uuid.toString().take(8)})"
        is Operation.WriteCharacteristic -> op.label
        is Operation.WriteDescriptor -> op.label
    }
}
