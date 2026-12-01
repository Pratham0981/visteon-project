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
 *
 * Each attached GATT link has a distinct monotonic [sessionId]. Once an operation
 * times out, the current session is marked wedged, pending work is dropped, no
 * further operations are dispatched on that session, late callbacks are ignored,
 * and [onTimeoutRecovery] is invoked to tear down and recover the link.
 */
class BleGattQueue internal constructor(
    private val scheduler: TimeoutScheduler,
    private val timeoutMs: Long = BleConstants.GATT_OP_TIMEOUT_MS,
    private val onWriteOutcome: (WriteOutcome) -> Unit = {},
    private val onDescriptorOutcome: (DescriptorWriteOutcome) -> Unit = {},
    private val onTimeoutRecovery: (Operation, Long) -> Unit = { _, _ -> },
    private val onLog: (String) -> Unit = {}
) {
    constructor(
        handler: Handler,
        onLog: (String) -> Unit
    ) : this(
        scheduler = HandlerTimeoutScheduler(handler),
        timeoutMs = BleConstants.GATT_OP_TIMEOUT_MS,
        onWriteOutcome = {},
        onDescriptorOutcome = {},
        onTimeoutRecovery = { _, _ -> },
        onLog = onLog
    )

    internal interface TimeoutScheduler {
        fun schedule(delayMs: Long, task: Runnable)
        fun cancel(task: Runnable)
    }

    internal class HandlerTimeoutScheduler(
        private val handler: Handler
    ) : TimeoutScheduler {
        override fun schedule(delayMs: Long, task: Runnable) {
            handler.postDelayed(task, delayMs)
        }

        override fun cancel(task: Runnable) {
            handler.removeCallbacks(task)
        }
    }

    internal sealed class DispatchOutcome {
        data object Started : DispatchOutcome()
        data class Failed(
            val status: Int? = null,
            val reason: String
        ) : DispatchOutcome()
    }

    internal interface GattSession {
        fun dispatch(op: Operation): DispatchOutcome
    }

    enum class OpKind {
        READ_CHAR,
        WRITE_CHAR,
        WRITE_DESC
    }

    sealed class WriteOutcome {
        abstract val operation: Operation.WriteCharacteristic
        abstract val sessionId: Long

        data class Acknowledged(
            override val operation: Operation.WriteCharacteristic,
            override val sessionId: Long
        ) : WriteOutcome()

        data class Failed(
            override val operation: Operation.WriteCharacteristic,
            override val sessionId: Long,
            val status: Int?,
            val reason: String
        ) : WriteOutcome()
    }

    sealed class DescriptorWriteOutcome {
        abstract val operation: Operation.WriteDescriptor
        abstract val sessionId: Long

        data class Acknowledged(
            override val operation: Operation.WriteDescriptor,
            override val sessionId: Long
        ) : DescriptorWriteOutcome()

        data class Failed(
            override val operation: Operation.WriteDescriptor,
            override val sessionId: Long,
            val status: Int?,
            val reason: String
        ) : DescriptorWriteOutcome()
    }

    sealed class Operation(
        val kind: OpKind,
        val targetUuid: UUID,
        val coalesceKey: String? = null
    ) {
        class ReadCharacteristic(
            targetUuid: UUID,
            val characteristic: BluetoothGattCharacteristic? = null
        ) : Operation(OpKind.READ_CHAR, targetUuid) {
            constructor(characteristic: BluetoothGattCharacteristic) : this(
                targetUuid = characteristic.uuid,
                characteristic = characteristic
            )
        }

        class WriteCharacteristic(
            targetUuid: UUID,
            val payload: ByteArray,
            val writeType: Int = WRITE_TYPE_DEFAULT,
            coalesceKey: String? = null,
            val label: String = "write",
            val tag: Any? = null,
            val characteristic: BluetoothGattCharacteristic? = null
        ) : Operation(OpKind.WRITE_CHAR, targetUuid, coalesceKey) {
            constructor(
                characteristic: BluetoothGattCharacteristic,
                payload: ByteArray,
                writeType: Int,
                coalesceKey: String? = null,
                label: String = "write",
                tag: Any? = null
            ) : this(
                targetUuid = characteristic.uuid,
                payload = payload,
                writeType = writeType,
                coalesceKey = coalesceKey,
                label = label,
                tag = tag,
                characteristic = characteristic
            )
        }

        class WriteDescriptor(
            targetUuid: UUID,
            val payload: ByteArray,
            val label: String = "cccd",
            val descriptor: BluetoothGattDescriptor? = null,
            val attempt: Int = 1
        ) : Operation(OpKind.WRITE_DESC, targetUuid) {
            constructor(
                descriptor: BluetoothGattDescriptor,
                payload: ByteArray,
                label: String = "cccd",
                attempt: Int = 1
            ) : this(
                targetUuid = descriptor.characteristic.uuid,
                payload = payload,
                label = label,
                descriptor = descriptor,
                attempt = attempt
            )

            fun retry(): WriteDescriptor = WriteDescriptor(
                targetUuid = targetUuid,
                payload = payload,
                label = label,
                descriptor = descriptor,
                attempt = attempt + 1
            )
        }

        fun matches(opKind: OpKind, uuid: UUID): Boolean =
            kind == opKind && targetUuid == uuid
    }

    private class InFlightOperation(
        val token: Long,
        val sessionId: Long,
        val operation: Operation
    )

    private val pending = ArrayDeque<Operation>()
    private var inFlight: InFlightOperation? = null
    private var activeSession: GattSession? = null
    private var activeSessionId: Long = 0L
    private var nextSessionId: Long = 1L
    private var nextOpToken: Long = 1L
    @Volatile
    private var sessionWedged: Boolean = false

    private val timeoutRunnable = Runnable {
        val timedOut = inFlight ?: return@Runnable
        if (timedOut.sessionId != activeSessionId || sessionWedged) {
            return@Runnable
        }
        sessionWedged = true
        inFlight = null
        pending.clear()
        onLog("GATT operation timed out (${describe(timedOut.operation)}); recovering link")
        onTimeoutRecovery(timedOut.operation, timedOut.sessionId)
    }

    fun attachGatt(gatt: BluetoothGatt?): Long =
        attachSession(gatt?.let { AndroidGattSession(it) })

    internal fun attachSession(session: GattSession?): Long {
        clear()
        activeSession = session
        activeSessionId = nextSessionId++
        sessionWedged = false
        return activeSessionId
    }

    fun currentSessionId(): Long = activeSessionId

    fun isSessionWedged(): Boolean = sessionWedged

    fun hasInFlight(): Boolean = inFlight != null

    fun pendingCount(): Int = pending.size

    fun enqueue(op: Operation): Boolean {
        if (activeSession == null || sessionWedged) {
            return false
        }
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
        return true
    }

    fun onCharacteristicRead(sessionId: Long, uuid: UUID): Operation.ReadCharacteristic? =
        onOperationCompleted(sessionId, OpKind.READ_CHAR, uuid, STATUS_SUCCESS)
            as? Operation.ReadCharacteristic

    fun onCharacteristicWrite(sessionId: Long, uuid: UUID, status: Int): WriteOutcome? {
        val current = matchAndComplete(sessionId, OpKind.WRITE_CHAR, uuid) ?: return null
        val writeOp = current.operation as Operation.WriteCharacteristic
        val outcome = if (status == STATUS_SUCCESS) {
            WriteOutcome.Acknowledged(writeOp, current.sessionId)
        } else {
            WriteOutcome.Failed(
                operation = writeOp,
                sessionId = current.sessionId,
                status = status,
                reason = "status=$status"
            )
        }
        onWriteOutcome(outcome)
        drainNext()
        return outcome
    }

    fun onDescriptorWrite(sessionId: Long, uuid: UUID): Operation.WriteDescriptor? =
        onOperationCompleted(sessionId, OpKind.WRITE_DESC, uuid, STATUS_SUCCESS)
            as? Operation.WriteDescriptor

    fun onOperationCompleted(
        sessionId: Long,
        kind: OpKind,
        uuid: UUID,
        status: Int = STATUS_SUCCESS
    ): Operation? {
        if (kind == OpKind.WRITE_CHAR) {
            return onCharacteristicWrite(sessionId, uuid, status)?.operation
        }
        val current = matchAndComplete(sessionId, kind, uuid) ?: return null
        if (kind == OpKind.WRITE_DESC) {
            val descOp = current.operation as Operation.WriteDescriptor
            val outcome = if (status == STATUS_SUCCESS) {
                DescriptorWriteOutcome.Acknowledged(descOp, current.sessionId)
            } else {
                DescriptorWriteOutcome.Failed(
                    operation = descOp,
                    sessionId = current.sessionId,
                    status = status,
                    reason = "status=$status"
                )
            }
            onDescriptorOutcome(outcome)
        }
        drainNext()
        return current.operation
    }

    fun clear() {
        scheduler.cancel(timeoutRunnable)
        pending.clear()
        inFlight = null
    }

    private fun matchAndComplete(
        sessionId: Long,
        kind: OpKind,
        uuid: UUID
    ): InFlightOperation? {
        val current = inFlight
        if (
            activeSession == null ||
            sessionWedged ||
            sessionId != activeSessionId ||
            current == null ||
            current.sessionId != sessionId ||
            !current.operation.matches(kind, uuid)
        ) {
            onLog("Ignoring unmatched GATT callback ($kind ${uuid.toString().take(8)})")
            return null
        }
        scheduler.cancel(timeoutRunnable)
        inFlight = null
        return current
    }

    private fun drainNext() {
        val session = activeSession ?: return
        if (sessionWedged || inFlight != null || pending.isEmpty()) {
            return
        }

        val sessionId = activeSessionId
        val next = pending.removeFirst()
        val entry = InFlightOperation(
            token = nextOpToken++,
            sessionId = sessionId,
            operation = next
        )
        inFlight = entry
        scheduler.schedule(timeoutMs, timeoutRunnable)

        val outcome = try {
            session.dispatch(next)
        } catch (sec: SecurityException) {
            DispatchOutcome.Failed(reason = "security error: ${sec.message}")
        }

        if (outcome is DispatchOutcome.Failed) {
            // Only clear if timeout/detach didn't already replace this entry.
            if (inFlight?.token == entry.token) {
                scheduler.cancel(timeoutRunnable)
                inFlight = null
            }
            onLog("Failed to start GATT ${describe(next)} (${outcome.reason})")
            if (next is Operation.WriteCharacteristic) {
                onWriteOutcome(
                    WriteOutcome.Failed(
                        operation = next,
                        sessionId = sessionId,
                        status = outcome.status,
                        reason = outcome.reason
                    )
                )
            } else if (next is Operation.WriteDescriptor) {
                onDescriptorOutcome(
                    DescriptorWriteOutcome.Failed(
                        operation = next,
                        sessionId = sessionId,
                        status = outcome.status,
                        reason = outcome.reason
                    )
                )
            }
            drainNext()
        }
    }

    private fun describe(op: Operation): String = when (op) {
        is Operation.ReadCharacteristic -> "read(${op.targetUuid.toString().take(8)})"
        is Operation.WriteCharacteristic -> op.label
        is Operation.WriteDescriptor -> op.label
    }

    internal class AndroidGattSession(
        private val gatt: BluetoothGatt,
        private val resolveCharacteristic: (UUID) -> BluetoothGattCharacteristic? = { null },
        private val resolveDescriptor: (UUID) -> BluetoothGattDescriptor? = { null }
    ) : GattSession {
        @SuppressLint("MissingPermission")
        override fun dispatch(op: Operation): DispatchOutcome {
            return when (op) {
                is Operation.ReadCharacteristic -> {
                    val ch = op.characteristic ?: resolveCharacteristic(op.targetUuid)
                        ?: return DispatchOutcome.Failed(reason = "missing characteristic")
                    if (gatt.readCharacteristic(ch)) {
                        DispatchOutcome.Started
                    } else {
                        DispatchOutcome.Failed(reason = "readCharacteristic returned false")
                    }
                }

                is Operation.WriteCharacteristic -> {
                    val ch = op.characteristic ?: resolveCharacteristic(op.targetUuid)
                        ?: return DispatchOutcome.Failed(reason = "missing characteristic")
                    val resolvedWriteType = when (op.writeType) {
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE ->
                            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        BluetoothGattCharacteristic.WRITE_TYPE_SIGNED ->
                            BluetoothGattCharacteristic.WRITE_TYPE_SIGNED
                        else -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val status = gatt.writeCharacteristic(ch, op.payload, resolvedWriteType)
                        if (status == BluetoothStatusCodes.SUCCESS) {
                            DispatchOutcome.Started
                        } else {
                            DispatchOutcome.Failed(status = status, reason = "status=$status")
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = op.payload
                        ch.writeType = resolvedWriteType
                        @Suppress("DEPRECATION")
                        if (gatt.writeCharacteristic(ch)) {
                            DispatchOutcome.Started
                        } else {
                            DispatchOutcome.Failed(reason = "writeCharacteristic returned false")
                        }
                    }
                }

                is Operation.WriteDescriptor -> {
                    val desc = op.descriptor ?: resolveDescriptor(op.targetUuid)
                        ?: return DispatchOutcome.Failed(reason = "missing descriptor")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val status = gatt.writeDescriptor(desc, op.payload)
                        if (status == BluetoothStatusCodes.SUCCESS) {
                            DispatchOutcome.Started
                        } else {
                            DispatchOutcome.Failed(status = status, reason = "status=$status")
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        desc.value = op.payload
                        @Suppress("DEPRECATION")
                        if (gatt.writeDescriptor(desc)) {
                            DispatchOutcome.Started
                        } else {
                            DispatchOutcome.Failed(reason = "writeDescriptor returned false")
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val STATUS_SUCCESS = 0
        private const val WRITE_TYPE_DEFAULT = 2
    }
}
