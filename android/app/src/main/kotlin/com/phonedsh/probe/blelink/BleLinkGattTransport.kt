// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Normative PDSH BLE Link GATT UUIDs and property flags (`spec/device/v1/ble-link.md`). */
public object BleLinkGattSpec {
    public val SERVICE_UUID: UUID = UUID.fromString("6e400100-7f1b-4c5a-9a1e-786c696e6b00")
    public val RX_UUID: UUID = UUID.fromString("6e400101-7f1b-4c5a-9a1e-786c696e6b00")
    public val TX_UUID: UUID = UUID.fromString("6e400102-7f1b-4c5a-9a1e-786c696e6b00")
    public val AUDIO_UP_UUID: UUID = UUID.fromString("6e400103-7f1b-4c5a-9a1e-786c696e6b00")
    public val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    public const val GATT_SUCCESS: Int = 0
    public const val STATE_DISCONNECTED: Int = 0
    public const val STATE_CONNECTED: Int = 2

    public const val PROPERTY_WRITE: Int = 0x08
    public const val PROPERTY_NOTIFY: Int = 0x10

    public const val REQUESTED_MTU: Int = 247
    public const val FALLBACK_MTU: Int = 23
    public const val MIN_WRITE_LIMIT: Int = 20
    public const val MAX_WRITE_LIMIT: Int = 244

    public val ENABLE_NOTIFICATION_VALUE: ByteArray = byteArrayOf(0x01, 0x00)
}

public data class BleLinkGattCharInfo(
    public val uuid: UUID,
    public val properties: Int,
    public val hasCccd: Boolean,
)

public data class BleLinkGattServiceInfo(
    public val uuid: UUID,
    public val characteristics: List<BleLinkGattCharInfo>,
)

/** Minimal GATT session seam enabling deterministic host JVM tests without Android stubs. */
public interface BleLinkGattSession {
    public fun requestMtu(mtu: Int): Boolean

    public fun discoverServices(): Boolean

    public fun services(): List<BleLinkGattServiceInfo>

    public fun setCharacteristicNotification(characteristicUuid: UUID, enable: Boolean): Boolean

    public fun writeDescriptor(characteristicUuid: UUID, descriptorUuid: UUID, value: ByteArray): Boolean

    public fun writeCharacteristicWithResponse(characteristicUuid: UUID, value: ByteArray): Boolean

    public fun disconnect()

    public fun close()
}

public interface BleLinkGattCallback {
    public fun onConnectionStateChange(session: BleLinkGattSession, status: Int, newState: Int)

    public fun onMtuChanged(session: BleLinkGattSession, mtu: Int, status: Int)

    public fun onServicesDiscovered(session: BleLinkGattSession, status: Int)

    public fun onDescriptorWrite(
        session: BleLinkGattSession,
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        status: Int,
    )

    public fun onCharacteristicWrite(
        session: BleLinkGattSession,
        characteristicUuid: UUID,
        status: Int,
    )

    public fun onCharacteristicChanged(
        session: BleLinkGattSession,
        characteristicUuid: UUID,
        value: ByteArray,
    )

    public fun onServiceChanged(session: BleLinkGattSession)
}

public fun interface BleLinkGattOps {
    public fun connect(callback: BleLinkGattCallback): BleLinkGattSession
}

public fun interface BleLinkTimerHandle {
    public fun cancel()
}

public fun interface BleLinkScheduler {
    public fun schedule(delayMillis: Long, action: () -> Unit): BleLinkTimerHandle
}

public class CoroutineBleLinkScheduler(
    private val scope: CoroutineScope,
) : BleLinkScheduler {
    override fun schedule(delayMillis: Long, action: () -> Unit): BleLinkTimerHandle {
        val job: Job = scope.launch {
            delay(delayMillis)
            action()
        }
        return BleLinkTimerHandle { job.cancel() }
    }
}

/**
 * Production Android `BluetoothGatt` bridge compatible with API 26-32 and API 33+.
 * Always connects with `BluetoothDevice.TRANSPORT_LE` and writes `ctl_rx` using
 * `WRITE_TYPE_DEFAULT` (write with response).
 */
public class AndroidBluetoothGattOps(
    private val context: Context,
    private val device: BluetoothDevice,
) : BleLinkGattOps {
    @SuppressLint("MissingPermission")
    override fun connect(callback: BleLinkGattCallback): BleLinkGattSession {
        val wrapper = AndroidGattSession()
        val gattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                val mappedState = when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> BleLinkGattSpec.STATE_CONNECTED
                    else -> BleLinkGattSpec.STATE_DISCONNECTED
                }
                callback.onConnectionStateChange(wrapper, status, mappedState)
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                callback.onMtuChanged(wrapper, mtu, status)
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                callback.onServicesDiscovered(wrapper, status)
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                val charUuid = descriptor.characteristic?.uuid ?: return
                callback.onDescriptorWrite(wrapper, charUuid, descriptor.uuid, status)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                callback.onCharacteristicWrite(wrapper, characteristic.uuid, status)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                callback.onCharacteristicChanged(wrapper, characteristic.uuid, value.copyOf())
            }

            @Suppress("DEPRECATION")
            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    val bytes = characteristic.value ?: return
                    callback.onCharacteristicChanged(wrapper, characteristic.uuid, bytes.copyOf())
                }
            }

            override fun onServiceChanged(gatt: BluetoothGatt) {
                callback.onServiceChanged(wrapper)
            }
        }
        val gatt = try {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (_: SecurityException) {
            null
        }
        wrapper.attach(gatt)
        return wrapper
    }

    private class AndroidGattSession : BleLinkGattSession {
        @Volatile
        private var gatt: BluetoothGatt? = null

        fun attach(instance: BluetoothGatt?) {
            gatt = instance
        }

        private fun findCharacteristic(uuid: UUID): BluetoothGattCharacteristic? {
            val services = gatt?.services ?: return null
            val matchingServices = services.filter { it.uuid == BleLinkGattSpec.SERVICE_UUID }
            if (matchingServices.size != 1) return null
            val matchingChars = matchingServices.first().characteristics.filter { it.uuid == uuid }
            return if (matchingChars.size == 1) matchingChars.first() else null
        }

        @SuppressLint("MissingPermission")
        override fun requestMtu(mtu: Int): Boolean = runCatching {
            gatt?.requestMtu(mtu) == true
        }.getOrDefault(false)

        @SuppressLint("MissingPermission")
        override fun discoverServices(): Boolean = runCatching {
            gatt?.discoverServices() == true
        }.getOrDefault(false)

        override fun services(): List<BleLinkGattServiceInfo> {
            val raw = gatt?.services ?: return emptyList()
            return raw.map { svc ->
                BleLinkGattServiceInfo(
                    uuid = svc.uuid,
                    characteristics = svc.characteristics.map { ch ->
                        BleLinkGattCharInfo(
                            uuid = ch.uuid,
                            properties = ch.properties,
                            hasCccd = ch.getDescriptor(BleLinkGattSpec.CCCD_UUID) != null,
                        )
                    },
                )
            }
        }

        @SuppressLint("MissingPermission")
        override fun setCharacteristicNotification(characteristicUuid: UUID, enable: Boolean): Boolean = runCatching {
            val instance = gatt ?: return false
            val ch = findCharacteristic(characteristicUuid) ?: return false
            instance.setCharacteristicNotification(ch, enable)
        }.getOrDefault(false)

        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        override fun writeDescriptor(
            characteristicUuid: UUID,
            descriptorUuid: UUID,
            value: ByteArray,
        ): Boolean = runCatching {
            val instance = gatt ?: return false
            val ch = findCharacteristic(characteristicUuid) ?: return false
            val desc = ch.getDescriptor(descriptorUuid) ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                instance.writeDescriptor(desc, value) == BluetoothStatusCodes.SUCCESS
            } else {
                desc.value = value
                instance.writeDescriptor(desc)
            }
        }.getOrDefault(false)

        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        override fun writeCharacteristicWithResponse(characteristicUuid: UUID, value: ByteArray): Boolean = runCatching {
            val instance = gatt ?: return false
            val ch = findCharacteristic(characteristicUuid) ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                instance.writeCharacteristic(
                    ch,
                    value,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ch.value = value
                instance.writeCharacteristic(ch)
            }
        }.getOrDefault(false)

        @SuppressLint("MissingPermission")
        override fun disconnect() {
            runCatching { gatt?.disconnect() }
        }

        @SuppressLint("MissingPermission")
        override fun close() {
            runCatching { gatt?.close() }
            gatt = null
        }
    }
}
