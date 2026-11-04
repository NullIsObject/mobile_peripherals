package com.example.mobile_peripherals

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class BluetoothMousePlugin(
    private val activity: Activity,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {
    private companion object {
        const val METHOD_CHANNEL = "mobile_peripherals/hid"
        const val STATE_CHANNEL = "mobile_peripherals/hid_state"
        const val REQUEST_PERMISSIONS = 7101
        const val REQUEST_ENABLE_BLUETOOTH = 7102
        const val REQUEST_DISCOVERABLE = 7103
        const val DISCOVERABLE_DURATION_SECONDS = 120
        const val PROFILE_TIMEOUT_MS = 6_000L
        const val REGISTRATION_TIMEOUT_MS = 6_000L
        const val CONNECTION_TIMEOUT_MS = 12_000L
        const val LAST_HOST_ADDRESS = "last_host_address"
        const val MAX_REPORT_DELTA = 127
        const val LEFT_BUTTON = 0x01
        const val RIGHT_BUTTON = 0x02

        val MOUSE_REPORT_DESCRIPTOR =
            byteArrayOf(
                0x05, 0x01, // Usage Page (Generic Desktop)
                0x09, 0x02, // Usage (Mouse)
                0xA1.toByte(), 0x01, // Collection (Application)
                0x09, 0x01, // Usage (Pointer)
                0xA1.toByte(), 0x00, // Collection (Physical)
                0x05, 0x09, // Usage Page (Buttons)
                0x19, 0x01, // Usage Minimum (1)
                0x29, 0x03, // Usage Maximum (3)
                0x15, 0x00, // Logical Minimum (0)
                0x25, 0x01, // Logical Maximum (1)
                0x95.toByte(), 0x03, // Report Count (3)
                0x75, 0x01, // Report Size (1)
                0x81.toByte(), 0x02, // Input (Data, Variable, Absolute)
                0x95.toByte(), 0x01, // Report Count (1)
                0x75, 0x05, // Report Size (5)
                0x81.toByte(), 0x03, // Input (Constant, Variable, Absolute)
                0x05, 0x01, // Usage Page (Generic Desktop)
                0x09, 0x30, // Usage (X)
                0x09, 0x31, // Usage (Y)
                0x09, 0x38, // Usage (Wheel)
                0x15, 0x81.toByte(), // Logical Minimum (-127)
                0x25, 0x7F, // Logical Maximum (127)
                0x75, 0x08, // Report Size (8)
                0x95.toByte(), 0x03, // Report Count (3)
                0x81.toByte(), 0x06, // Input (Data, Variable, Relative)
                0xC0.toByte(), // End Collection
                0xC0.toByte(), // End Collection
            )
    }

    private val methodChannel = MethodChannel(messenger, METHOD_CHANNEL)
    private val stateChannel = EventChannel(messenger, STATE_CHANNEL)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val preferences =
        activity.getSharedPreferences("mobile_peripherals", Context.MODE_PRIVATE)

    private var eventSink: EventChannel.EventSink? = null
    private var hidDevice: BluetoothHidDevice? = null
    private var connectedDevice: BluetoothDevice? = null
    private var activeHost: BluetoothDevice? = null

    @Volatile
    private var protocolMode = BluetoothHidDevice.PROTOCOL_REPORT_MODE.toInt()
    private var currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
    private var lastState = stateMap("idle")
    private var sessionActive = false
    private var hidRegistered = false
    private var profileRequestPending = false
    private var registrationRequestPending = false
    private var discoveryRequestPending = false
    private var pendingStartAfterPermission = false
    private var receiverRegistered = false
    private var connectionAttemptId = 0L

    // HID reports are written on a dedicated thread: sendReport() is a binder
    // round trip into the Bluetooth stack and blocking the platform main thread
    // with it at 120 Hz delays touch delivery and makes the cursor stutter.
    private var reportThread: HandlerThread? = null
    private var reportHandler: Handler? = null

    @Volatile
    private var reportGeneration = 0L

    private val bluetoothAdapter: BluetoothAdapter?
        get() =
            (activity.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                ?.adapter

    private val profileListener =
        object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                profileRequestPending = false
                if (profile != BluetoothProfile.HID_DEVICE ||
                    proxy !is BluetoothHidDevice
                ) {
                    fail("HID_PROFILE_UNAVAILABLE", "此设备不支持蓝牙 HID 设备模式。")
                    return
                }
                hidDevice = proxy
                if (!sessionActive) {
                    closeProfileProxy(proxy)
                    return
                }
                registerHidApplication()
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile != BluetoothProfile.HID_DEVICE) {
                    return
                }
                hidDevice = null
                hidRegistered = false
                if (sessionActive) {
                    fail("HID_PROFILE_UNAVAILABLE", "蓝牙 HID 服务已断开，请重试。")
                }
            }
        }

    private val hidCallback =
        object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(
                pluggedDevice: BluetoothDevice?,
                registered: Boolean,
            ) {
                registrationRequestPending = false
                hidRegistered = registered
                if (!sessionActive) {
                    return
                }
                if (!registered) {
                    hidRegistered = false
                    connectedDevice = null
                    currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
                    if (bluetoothAdapter?.isEnabled != true) {
                        publishState("bluetoothOff", message = "蓝牙已关闭，请重新启动鼠标模式。")
                        clearKeepScreenOn()
                        sessionActive = false
                        closeCurrentProfileProxy()
                        releaseBluetoothReceiver()
                    } else {
                        fail("REGISTRATION_FAILED", "蓝牙鼠标服务已注销，请重新启动。")
                    }
                    return
                }

                pluggedDevice?.let {
                    activeHost = it
                }
                publishState("registering", message = "蓝牙鼠标服务已就绪，正在请求可发现权限。")
                launchDiscoverability()
            }

            override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
                if (!sessionActive) {
                    return
                }
                val previousState = currentConnectionState
                currentConnectionState = state
                activeHost = device
                when (state) {
                    BluetoothProfile.STATE_CONNECTING -> {
                        connectedDevice = null
                        publishState(
                            "connecting",
                            hostName = deviceName(device),
                            message = "正在建立蓝牙鼠标连接。",
                        )
                    }
                    BluetoothProfile.STATE_CONNECTED -> {
                        connectionAttemptId++
                        connectedDevice = device
                        rememberHost(device)
                        publishState(
                            "connected",
                            hostName = deviceName(device),
                            message = "蓝牙鼠标连接成功。",
                        )
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        connectedDevice = null
                        if (previousState == BluetoothProfile.STATE_CONNECTED ||
                            previousState == BluetoothProfile.STATE_CONNECTING
                        ) {
                            publishState(
                                "error",
                                hostName = deviceName(device),
                                errorCode = "HOST_DISCONNECTED",
                                message = "电脑已断开连接，可以重试。",
                            )
                        }
                    }
                }
            }

            override fun onGetReport(
                device: BluetoothDevice,
                type: Byte,
                id: Byte,
                bufferSize: Int,
            ) {
                val report = inputReport(protocolMode, bufferSize)
                hidDevice?.replyReport(device, type, id, report)
            }

            override fun onSetReport(
                device: BluetoothDevice,
                type: Byte,
                id: Byte,
                data: ByteArray,
            ) {
                hidDevice?.reportError(
                    device,
                    BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ,
                )
            }

            override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
                protocolMode = protocol.toInt()
            }

            override fun onVirtualCableUnplug(device: BluetoothDevice) {
                connectedDevice = null
                currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
                if (sessionActive) {
                    publishState(
                        "error",
                        hostName = deviceName(device),
                        errorCode = "HOST_DISCONNECTED",
                        message = "电脑已移除虚拟 HID 连接，可以重试。",
                    )
                }
            }
        }

    private val bluetoothReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        if (!sessionActive) {
                            return
                        }
                        val device = bluetoothDeviceFrom(intent) ?: return
                        if (device.bondState == BluetoothDevice.BOND_BONDED) {
                            rememberHost(device)
                            connectToHost(device)
                        }
                    }
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val state =
                            intent.getIntExtra(
                                BluetoothAdapter.EXTRA_STATE,
                                BluetoothAdapter.ERROR,
                            )
                        if (state == BluetoothAdapter.STATE_OFF && sessionActive) {
                            connectedDevice = null
                            currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
                            sessionActive = false
                            hidRegistered = false
                            clearKeepScreenOn()
                            publishState(
                                "bluetoothOff",
                                message = "蓝牙已关闭，请重新启动鼠标模式。",
                            )
                            closeCurrentProfileProxy()
                            releaseBluetoothReceiver()
                        }
                    }
                }
            }
        }

    fun attach() {
        methodChannel.setMethodCallHandler(this)
        stateChannel.setStreamHandler(this)
        ensureReportHandler()
    }

    fun detach() {
        stopSessionInternal(emitIdle = false)
        releaseReportHandler()
        methodChannel.setMethodCallHandler(null)
        stateChannel.setStreamHandler(null)
        eventSink = null
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events
        events?.success(lastState)
    }

    override fun onCancel(arguments: Any?) {
        eventSink = null
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "startSession" -> result.success(startSession())
            "requestDiscoverable" -> result.success(requestDiscoverable())
            "retryConnection" -> result.success(retryConnection())
            "sendMove" -> {
                val dx = (call.argument<Number>("dx") ?: 0).toInt()
                val dy = (call.argument<Number>("dy") ?: 0).toInt()
                sendMovement(dx, dy, result)
            }
            "sendClick" -> sendClick(LEFT_BUTTON, result)
            "sendRightClick" -> sendClick(RIGHT_BUTTON, result)
            "stopSession" -> {
                stopSessionInternal(emitIdle = true)
                result.success(null)
            }
            "openAppSettings" -> {
                openAppSettings()
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode != REQUEST_PERMISSIONS || !pendingStartAfterPermission) {
            return
        }
        pendingStartAfterPermission = false
        if (grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        ) {
            continueStart()
        } else {
            sessionActive = false
            clearKeepScreenOn()
            publishState(
                "permissionDenied",
                errorCode = "PERMISSION_DENIED",
                message = "没有“附近设备”权限，无法创建蓝牙鼠标。",
            )
        }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int) {
        when (requestCode) {
            REQUEST_ENABLE_BLUETOOTH -> {
                if (resultCode == Activity.RESULT_OK) {
                    continueStart()
                } else {
                    sessionActive = false
                    clearKeepScreenOn()
                    publishState(
                        "bluetoothOff",
                        message = "蓝牙未开启，无法启动蓝牙鼠标。",
                    )
                }
            }
            REQUEST_DISCOVERABLE -> {
                discoveryRequestPending = false
                if (resultCode > 0) {
                    val seconds = resultCode.coerceAtMost(300)
                    publishState(
                        "discoverable",
                        hostName = activeHost?.let(::deviceName),
                        message = "请在电脑的蓝牙设置中搜索并配对此手机。",
                        discoverableUntilEpochMs =
                            System.currentTimeMillis() + seconds * 1_000L,
                    )
                } else {
                    fail(
                        "DISCOVERY_DENIED",
                        "未允许手机被附近设备发现，请重新授权或检查系统蓝牙设置。",
                    )
                }
            }
        }
    }

    private fun startSession(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            publishState(
                "unsupported",
                errorCode = "UNSUPPORTED_PLATFORM",
                message = "Android 9 或更高版本才支持蓝牙 HID 鼠标。",
            )
            return false
        }
        if (bluetoothAdapter == null) {
            publishState(
                "unsupported",
                errorCode = "BLUETOOTH_UNAVAILABLE",
                message = "此设备没有可用的蓝牙适配器。",
            )
            return false
        }

        sessionActive = true
        keepScreenOn()
        if (!hasRequiredPermissions()) {
            pendingStartAfterPermission = true
            publishState(
                "permissionDenied",
                errorCode = "PERMISSION_DENIED",
                message = "正在请求连接附近蓝牙设备所需的权限。",
            )
            activity.requestPermissions(requiredPermissions(), REQUEST_PERMISSIONS)
            return true
        }

        continueStart()
        return true
    }

    private fun continueStart() {
        if (!sessionActive) {
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null) {
            fail("BLUETOOTH_UNAVAILABLE", "此设备没有可用的蓝牙适配器。")
            return
        }
        if (!adapter.isEnabled) {
            publishState(
                "bluetoothOff",
                errorCode = "BLUETOOTH_OFF",
                message = "请允许开启蓝牙，然后继续连接。",
            )
            requestEnableBluetooth()
            return
        }

        publishState("registering", message = "正在注册蓝牙鼠标服务。")
        if (hidDevice != null) {
            registerHidApplication()
            return
        }
        if (profileRequestPending) {
            return
        }

        profileRequestPending = true
        val accepted =
            adapter.getProfileProxy(
                activity,
                profileListener,
                BluetoothProfile.HID_DEVICE,
            )
        if (!accepted) {
            profileRequestPending = false
            fail("HID_PROFILE_UNAVAILABLE", "无法获取蓝牙 HID 设备服务。")
            return
        }
        mainHandler.postDelayed(
            {
                if (profileRequestPending && sessionActive) {
                    profileRequestPending = false
                    fail("HID_PROFILE_UNAVAILABLE", "获取蓝牙 HID 服务超时，请重试。")
                }
            },
            PROFILE_TIMEOUT_MS,
        )
    }

    private fun registerHidApplication() {
        val device = hidDevice ?: return
        if (registrationRequestPending) {
            return
        }

        registrationRequestPending = true
        ensureBluetoothReceiver()
        val sdp =
            BluetoothHidDeviceAppSdpSettings(
                "手机鼠标",
                "Touchscreen Bluetooth Mouse",
                "Mobile Peripherals",
                BluetoothHidDevice.SUBCLASS1_MOUSE,
                MOUSE_REPORT_DESCRIPTOR,
            )
        val accepted =
            device.registerApp(
                sdp,
                null,
                null as BluetoothHidDeviceAppQosSettings?,
                activity.mainExecutor,
                hidCallback,
            )
        if (!accepted) {
            registrationRequestPending = false
            fail("REGISTRATION_FAILED", "无法注册蓝牙 HID 鼠标服务。")
            return
        }
        mainHandler.postDelayed(
            {
                if (registrationRequestPending && sessionActive) {
                    registrationRequestPending = false
                    fail("REGISTRATION_FAILED", "注册蓝牙鼠标服务超时，请重试。")
                }
            },
            REGISTRATION_TIMEOUT_MS,
        )
    }

    private fun requestDiscoverable(): Boolean {
        if (!sessionActive) {
            return startSession()
        }
        if (!hidRegistered) {
            return startSession()
        }
        return launchDiscoverability()
    }

    private fun launchDiscoverability(): Boolean {
        if (discoveryRequestPending || !sessionActive || !hidRegistered) {
            return false
        }
        discoveryRequestPending = true
        return try {
            activity.startActivityForResult(
                Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(
                    BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION,
                    DISCOVERABLE_DURATION_SECONDS,
                ),
                REQUEST_DISCOVERABLE,
            )
            true
        } catch (error: SecurityException) {
            discoveryRequestPending = false
            fail("DISCOVERY_DENIED", "没有将手机设为可被发现的权限：${error.message}")
            false
        } catch (error: Exception) {
            discoveryRequestPending = false
            fail("DISCOVERY_DENIED", "无法打开系统可发现设置：${error.message}")
            false
        }
    }

    private fun retryConnection(): Boolean {
        if (!sessionActive) {
            return startSession()
        }
        if (!hidRegistered) {
            return startSession()
        }

        activeHost?.let {
            if (it.bondState == BluetoothDevice.BOND_BONDED) {
                return connectToHost(it)
            }
        }
        val address = preferences.getString(LAST_HOST_ADDRESS, null)
        if (!address.isNullOrBlank()) {
            val adapter = bluetoothAdapter
            val device = runCatching { adapter?.getRemoteDevice(address) }.getOrNull()
            if (device != null && device.bondState == BluetoothDevice.BOND_BONDED) {
                activeHost = device
                return connectToHost(device)
            }
        }
        return launchDiscoverability()
    }

    private fun connectToHost(device: BluetoothDevice): Boolean {
        val hid = hidDevice ?: return false
        if (!hidRegistered || !sessionActive) {
            return false
        }
        val attemptId = ++connectionAttemptId
        currentConnectionState = BluetoothProfile.STATE_CONNECTING
        publishState(
            "connecting",
            hostName = deviceName(device),
            message = "正在建立蓝牙鼠标连接。",
        )
        val accepted = hid.connect(device)
        if (!accepted) {
            currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
            fail("CONNECTION_FAILED", "无法连接电脑，请确认电脑在附近并重试。")
            return false
        }
        mainHandler.postDelayed(
            {
                if (attemptId == connectionAttemptId &&
                    currentConnectionState == BluetoothProfile.STATE_CONNECTING &&
                    sessionActive
                ) {
                    currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
                    fail("CONNECTION_FAILED", "连接电脑超时，请确认电脑在附近并重试。")
                }
            },
            CONNECTION_TIMEOUT_MS,
        )
        return true
    }

    private fun sendMovement(
        rawDx: Int,
        rawDy: Int,
        result: MethodChannel.Result,
    ) {
        val device = connectedDevice
        val hid = hidDevice
        if (device == null || hid == null) {
            result.success(false)
            return
        }
        val dx = rawDx.coerceIn(-MAX_REPORT_DELTA, MAX_REPORT_DELTA)
        val dy = rawDy.coerceIn(-MAX_REPORT_DELTA, MAX_REPORT_DELTA)
        if (dx == 0 && dy == 0) {
            result.success(true)
            return
        }
        val report = inputReport(protocolMode, 0, dx, dy)
        postReport(result) {
            if (connectedDevice !== device) {
                false
            } else {
                hid.sendReport(device, 0, report)
            }
        }
    }

    private fun sendClick(buttonMask: Int, result: MethodChannel.Result) {
        val device = connectedDevice
        val hid = hidDevice
        if (device == null || hid == null) {
            result.success(false)
            return
        }
        postReport(result) {
            if (connectedDevice !== device) {
                return@postReport false
            }
            val down =
                hid.sendReport(
                    device,
                    0,
                    inputReport(protocolMode, 0, buttons = buttonMask),
                )
            val up = hid.sendReport(device, 0, inputReport(protocolMode, 0, buttons = 0))
            down && up
        }
    }

    private fun ensureReportHandler(): Handler? {
        reportHandler?.let { return it }
        val thread = HandlerThread("BluetoothMouseReports").apply { start() }
        val handler = Handler(thread.looper)
        reportThread = thread
        reportHandler = handler
        return handler
    }

    private fun releaseReportHandler() {
        reportHandler = null
        reportThread?.quitSafely()
        reportThread = null
    }

    private fun postReport(result: MethodChannel.Result, block: () -> Boolean) {
        val handler = ensureReportHandler()
        if (handler == null) {
            result.success(false)
            return
        }
        val generation = reportGeneration
        val posted =
            handler.post {
                val sent =
                    if (generation != reportGeneration) {
                        false
                    } else {
                        runCatching(block).getOrDefault(false)
                    }
                result.success(sent)
            }
        if (!posted) {
            result.success(false)
        }
    }

    private fun inputReport(
        protocol: Int,
        minimumSize: Int,
        dx: Int = 0,
        dy: Int = 0,
        buttons: Int = 0,
    ): ByteArray {
        val bootMode = protocol == BluetoothHidDevice.PROTOCOL_BOOT_MODE.toInt()
        val normalLength = if (bootMode) 3 else 4
        val length = maxOf(normalLength, minimumSize)
        return ByteArray(length).also { report ->
            report[0] = buttons.toByte()
            report[1] = dx.toByte()
            report[2] = dy.toByte()
        }
    }

    private fun stopSessionInternal(emitIdle: Boolean) {
        val shouldSendRelease = connectedDevice != null
        if (shouldSendRelease) {
            sendClickRelease()
        }
        val wasRegistered = hidRegistered
        val registeredHidDevice = hidDevice
        sessionActive = false
        hidRegistered = false
        connectedDevice = null
        currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
        registrationRequestPending = false
        profileRequestPending = false
        discoveryRequestPending = false
        connectionAttemptId++
        // Any report still queued on the sender thread must not reach the host
        // after the app has been unregistered.
        reportGeneration++
        if (wasRegistered) {
            runCatching { registeredHidDevice?.unregisterApp() }
        }
        releaseBluetoothReceiver()
        closeCurrentProfileProxy()
        clearKeepScreenOn()
        if (emitIdle) {
            publishState("idle", message = "鼠标模式已停止。")
        }
    }

    private fun sendClickRelease() {
        val device = connectedDevice ?: return
        val hid = hidDevice ?: return
        runCatching {
            hid.sendReport(device, 0, inputReport(protocolMode, 0, buttons = 0))
        }
    }

    private fun closeCurrentProfileProxy() {
        val proxy = hidDevice
        hidDevice = null
        proxy?.let(::closeProfileProxy)
    }

    private fun closeProfileProxy(proxy: BluetoothProfile) {
        runCatching {
            bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy)
        }
    }

    private fun rememberHost(device: BluetoothDevice) {
        activeHost = device
        preferences.edit().putString(LAST_HOST_ADDRESS, device.address).apply()
    }

    private fun deviceName(device: BluetoothDevice): String? {
        if (!hasConnectPermission()) {
            return device.address
        }
        return runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: device.address
    }

    private fun ensureBluetoothReceiver() {
        if (receiverRegistered) {
            return
        }
        val filter =
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(
                bluetoothReceiver,
                filter,
                Context.RECEIVER_NOT_EXPORTED,
            )
        } else {
            @Suppress("DEPRECATION")
            activity.registerReceiver(bluetoothReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun releaseBluetoothReceiver() {
        if (!receiverRegistered) {
            return
        }
        runCatching { activity.unregisterReceiver(bluetoothReceiver) }
        receiverRegistered = false
    }

    private fun requestEnableBluetooth() {
        try {
            activity.startActivityForResult(
                Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
                REQUEST_ENABLE_BLUETOOTH,
            )
        } catch (error: SecurityException) {
            fail("BLUETOOTH_OFF", "没有权限开启蓝牙：${error.message}")
        }
    }

    private fun requiredPermissions(): Array<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return emptyArray()
        }
        return arrayOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE,
        )
    }

    private fun hasRequiredPermissions(): Boolean =
        requiredPermissions().all {
            activity.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun localBluetoothName(): String? {
        if (!hasConnectPermission()) {
            return null
        }
        return runCatching { bluetoothAdapter?.name }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private fun keepScreenOn() {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun clearKeepScreenOn() {
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun openAppSettings() {
        activity.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${activity.packageName}"),
            ),
        )
    }

    private fun fail(code: String, message: String) {
        publishState("error", errorCode = code, message = message)
    }

    private fun publishState(
        phase: String,
        hostName: String? = activeHost?.let(::deviceName),
        localDeviceName: String? = localBluetoothName(),
        errorCode: String? = null,
        message: String? = null,
        discoverableUntilEpochMs: Long? = null,
    ) {
        lastState =
            stateMap(
                phase = phase,
                hostName = hostName,
                localDeviceName = localDeviceName,
                errorCode = errorCode,
                message = message,
                discoverableUntilEpochMs = discoverableUntilEpochMs,
            )
        eventSink?.success(lastState)
    }

    private fun stateMap(
        phase: String,
        hostName: String? = null,
        localDeviceName: String? = localBluetoothName(),
        errorCode: String? = null,
        message: String? = null,
        discoverableUntilEpochMs: Long? = null,
    ): Map<String, Any?> =
        linkedMapOf(
            "phase" to phase,
            "hostName" to hostName,
            "localDeviceName" to localDeviceName,
            "errorCode" to errorCode,
            "message" to message,
            "discoverableUntilEpochMs" to discoverableUntilEpochMs,
        )

    @Suppress("DEPRECATION")
    private fun bluetoothDeviceFrom(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
}
