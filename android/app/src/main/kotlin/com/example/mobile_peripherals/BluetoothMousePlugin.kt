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
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.security.MessageDigest
import kotlin.math.max

class BluetoothMousePlugin(
    private val activity: Activity,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {
    private companion object {
        const val TAG = "PrecisionTouchpad"
        const val METHOD_CHANNEL = "mobile_peripherals/hid"
        const val STATE_CHANNEL = "mobile_peripherals/hid_state"
        const val REQUEST_PERMISSIONS = 7101
        const val REQUEST_ENABLE_BLUETOOTH = 7102
        const val REQUEST_DISCOVERABLE = 7103
        const val DISCOVERABLE_DURATION_SECONDS = 120
        const val PROFILE_TIMEOUT_MS = 6_000L
        const val REGISTRATION_TIMEOUT_MS = 6_000L
        const val CONNECTION_TIMEOUT_MS = 20_000L
        const val PTP_HANDSHAKE_TIMEOUT_MS = 3_000L
        const val LAST_HOST_ADDRESS = "last_host_address"
        const val HOST_DESCRIPTOR_FINGERPRINT = "host_descriptor_fingerprint"
        const val SESSION_REQUESTED = "session_requested"
        const val DISCOVERABLE_UNTIL = "discoverable_until"
        const val MAX_REPORT_DELTA = 127
        const val LEFT_BUTTON = 0x01
        const val RIGHT_BUTTON = 0x02
    }

    private val methodChannel = MethodChannel(messenger, METHOD_CHANNEL)
    private val stateChannel = EventChannel(messenger, STATE_CHANNEL)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val preferences =
        activity.getSharedPreferences("mobile_peripherals", Context.MODE_PRIVATE)
    private val vibrator: Vibrator? =
        runCatching {
            activity.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }.getOrNull()

    // A phone vibration motor is not a Windows PTP haptic actuator. Advertising
    // haptics without a real force sensor and click actuator makes Windows treat
    // the surface as a haptic clickpad and can reject otherwise valid input.
    private val supportsHaptics = false

    private var descriptorPlan: PtpDescriptorPlan = createDescriptorPlan()

    private fun createDescriptorPlan(): PtpDescriptorPlan {
        val (panelWidth, panelHeight) = panelDimensionsMm()
        return PrecisionTouchpadDescriptor(panelWidth, panelHeight, supportsHaptics).plan()
    }

    private val descriptor: ByteArray
        get() = descriptorPlan.descriptor

    private var eventSink: EventChannel.EventSink? = null
    private var hidDevice: BluetoothHidDevice? = null
    private var connectedDevice: BluetoothDevice? = null
    private var activeHost: BluetoothDevice? = null

    @Volatile
    private var protocolMode = BluetoothHidDevice.PROTOCOL_REPORT_MODE.toInt()
    private var currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
    private var sessionActive = false
    private var hidRegistered = false
    private var profileRequestPending = false
    private var registrationRequestPending = false
    private var discoveryRequestPending = false
    private var pendingStartAfterPermission = false
    private var receiverRegistered = false
    private var connectionAttemptId = 0L
    private var pendingReconnectAfterRegistration = false
    private var registrationRecoveryAttempts = 0
    private var inputMode = PtpInputMode.AWAITING_HOST
    private var surfaceReportingEnabled = true
    private var buttonReportingEnabled = true
    private var latencyMode = 0
    private var buttonThresholdLevel = PrecisionTouchpadProtocol.DEFAULT_BUTTON_LEVEL
    private var hapticIntensityLevel =
        PrecisionTouchpadProtocol.DEFAULT_HAPTIC_INTENSITY_LEVEL
    private var latestContacts = emptyList<PtpContactInput>()
    private var latestScanTime = 0
    private var previousButtonPressed = false
    private var touchFramesBlockedUntilEmpty = false
    private var handshakeAttemptId = 0L
    private var certificationBlob =
        PrecisionTouchpadProtocol.placeholderCertificationBlob()
    private var lastState = stateMap("idle")
    private var discoverableUntilEpochMs =
        preferences.getLong(DISCOVERABLE_UNTIL, 0L)
    private val descriptorFingerprint: String by lazy {
        MessageDigest.getInstance("SHA-256")
            .digest(descriptor)
            .joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }
    }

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
                    if (bluetoothAdapter?.isEnabled == true &&
                        registrationRecoveryAttempts < 3
                    ) {
                        registrationRecoveryAttempts++
                        knownBondedHost()?.let {
                            pendingReconnectAfterRegistration = true
                        }
                        Log.i(
                            TAG,
                            "HID app unregistered unexpectedly; " +
                                "recovery attempt=$registrationRecoveryAttempts",
                        )
                        publishState(
                            "registering",
                            message = "蓝牙服务已重新连接，正在恢复 HID 服务。",
                        )
                        mainHandler.postDelayed(
                            {
                                if (sessionActive &&
                                    bluetoothAdapter?.isEnabled == true
                                ) {
                                    registerHidApplication()
                                }
                            },
                            500L,
                        )
                        return
                    }
                    if (bluetoothAdapter?.isEnabled != true) {
                        publishState(
                            "bluetoothOff",
                            message = "蓝牙已关闭，请重新启动触摸板模式。",
                        )
                        clearKeepScreenOn()
                        sessionActive = false
                        closeCurrentProfileProxy()
                        releaseBluetoothReceiver()
                    } else {
                        fail("REGISTRATION_FAILED", "蓝牙触摸板服务已注销，请重新启动。")
                    }
                    return
                }

                registrationRecoveryAttempts = 0
                Log.i(
                    TAG,
                    "HID app registered; kind=${descriptorPlan.kind}; " +
                        "bytes=${descriptor.size}; contacts=${descriptorPlan.maxContacts}; " +
                        "haptics=$supportsHaptics; fingerprint=$descriptorFingerprint; " +
                        "descriptor=${descriptor.toHex(Int.MAX_VALUE)}",
                )
                pluggedDevice?.let {
                    activeHost = it
                }
                publishState(
                    "registering",
                    message = "蓝牙触摸板服务已就绪，正在请求可发现权限。",
                )
                if (pendingReconnectAfterRegistration) {
                    pendingReconnectAfterRegistration = false
                    knownBondedHost()
                        ?.let { connectToHost(it) }
                    return
                }
                knownBondedHost()?.let { host ->
                    if (descriptorChangedForHost()) {
                        markRepairRequired(
                            "PTP_DESCRIPTOR_CHANGED",
                            "电脑仍缓存旧版触摸板描述符，请重新配对。",
                        )
                    } else {
                        connectToHost(host)
                    }
                    return
                }
                if (discoverableUntilEpochMs > System.currentTimeMillis()) {
                    return
                }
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
                            message = "正在建立蓝牙触摸板连接。",
                        )
                    }
                    BluetoothProfile.STATE_CONNECTED -> {
                        connectionAttemptId++
                        connectedDevice = device
                        rememberHost(device)
                        resetHostNegotiatedState()
                        if (hostAlreadyAcceptedDescriptor(device)) {
                            inputMode = PtpInputMode.PRECISION_TOUCHPAD
                            touchFramesBlockedUntilEmpty = false
                        }
                        publishState(
                            "connected",
                            hostName = deviceName(device),
                            message = "蓝牙连接成功，正在等待主机选择报告模式。",
                        )
                        waitForHostHandshake(device)
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        handshakeAttemptId++
                        releaseCurrentInput()
                        connectedDevice = null
                        resetHostNegotiatedState()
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
                val reportId = id.toInt() and 0xff
                Log.i(
                    TAG,
                    "GET_REPORT type=$type id=$reportId buffer=$bufferSize",
                )
                val report =
                    when (type) {
                        BluetoothHidDevice.REPORT_TYPE_FEATURE ->
                            featureReport(reportId)
                        BluetoothHidDevice.REPORT_TYPE_INPUT ->
                            inputReportFor(reportId)
                        else -> null
                    }
                if (report == null) {
                    hidDevice?.reportError(
                        device,
                        BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ,
                    )
                } else {
                    hidDevice?.replyReport(device, type, id, report)
                }
            }

            override fun onSetReport(
                device: BluetoothDevice,
                type: Byte,
                id: Byte,
                data: ByteArray,
            ) {
                Log.i(
                    TAG,
                    "SET_REPORT type=$type id=${id.toInt() and 0xff} data=${data.toHex()}",
                )
                val accepted =
                    type == BluetoothHidDevice.REPORT_TYPE_FEATURE &&
                        handleFeatureReport(id.toInt() and 0xff, data)
                if (!accepted) {
                    hidDevice?.reportError(
                        device,
                        BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ,
                    )
                }
            }

            override fun onInterruptData(
                device: BluetoothDevice,
                reportId: Byte,
                data: ByteArray,
            ) {
                if ((reportId.toInt() and 0xff) == PtpReportIds.HAPTIC_OUTPUT) {
                    playHapticCommand(PrecisionTouchpadProtocol.parseHapticOutput(data))
                }
            }

            override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
                protocolMode = protocol.toInt() and 0xff
                Log.i(TAG, "SET_PROTOCOL mode=$protocolMode")
                if (protocolMode == BluetoothHidDevice.PROTOCOL_BOOT_MODE.toInt() &&
                    descriptorContainsMouseCollection()
                ) {
                    switchInputMode(PtpInputMode.MOUSE_FALLBACK)
                }
            }

            override fun onVirtualCableUnplug(device: BluetoothDevice) {
                releaseCurrentInput()
                connectedDevice = null
                currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
                resetHostNegotiatedState()
                if (sessionActive) {
                    publishState(
                        "error",
                        hostName = deviceName(device),
                        errorCode = "HOST_DISCONNECTED",
                        message = "电脑已移除 HID 连接，可以重试。",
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
                            releaseCurrentInput()
                            connectedDevice = null
                            currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
                            sessionActive = false
                            hidRegistered = false
                            resetHostNegotiatedState()
                            clearKeepScreenOn()
                            publishState(
                                "bluetoothOff",
                                message = "蓝牙已关闭，请重新启动触摸板模式。",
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
        if (preferences.getBoolean(SESSION_REQUESTED, false) && !sessionActive) {
            mainHandler.post {
                if (!sessionActive) {
                    startSession()
                }
            }
        }
    }

    fun detach() {
        stopSessionInternal(emitIdle = false, clearRequested = false)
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
            "ensureSession" -> result.success(ensureSession())
            "resetPairing" -> result.success(resetKnownHostPairing())
            "sendMove" -> {
                val dx = (call.argument<Number>("dx") ?: 0).toInt()
                val dy = (call.argument<Number>("dy") ?: 0).toInt()
                sendMovement(dx, dy, result)
            }
            "sendClick" -> sendClick(LEFT_BUTTON, result)
            "sendRightClick" -> sendClick(RIGHT_BUTTON, result)
            "sendTouchFrame" -> sendTouchFrame(call, result)
            "cancelTouches" -> cancelTouches(result)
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
                message = "缺少“附近设备”权限，无法创建蓝牙触摸板。",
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
                        message = "蓝牙未开启，无法启动蓝牙触摸板。",
                    )
                }
            }
            REQUEST_DISCOVERABLE -> {
                discoveryRequestPending = false
                if (resultCode > 0) {
                    val seconds = resultCode.coerceAtMost(300)
                    discoverableUntilEpochMs =
                        System.currentTimeMillis() + seconds * 1_000L
                    preferences
                        .edit()
                        .putLong(DISCOVERABLE_UNTIL, discoverableUntilEpochMs)
                        .apply()
                    publishState(
                        "discoverable",
                        hostName = activeHost?.let(::deviceName),
                        message = "请在电脑的蓝牙设置中搜索并配对此手机。",
                        discoverableUntilEpochMs = discoverableUntilEpochMs,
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
                message = "Android 9 或更高版本才支持蓝牙 HID 设备。",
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
        preferences.edit().putBoolean(SESSION_REQUESTED, true).apply()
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

        publishState("registering", message = "正在注册蓝牙 Precision Touchpad 服务。")
        if (hidDevice != null) {
            registerHidApplication()
            return
        }
        requestHidProfile()
    }

    private fun requestHidProfile() {
        if (profileRequestPending) {
            return
        }

        val adapter = bluetoothAdapter ?: return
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
        val subclass =
            when (descriptorPlan.kind) {
                PtpDescriptorKind.FULL,
                PtpDescriptorKind.COMPACT,
                -> BluetoothHidDevice.SUBCLASS2_DIGITIZER_TABLET
                PtpDescriptorKind.MOUSE_FALLBACK ->
                    BluetoothHidDevice.SUBCLASS1_MOUSE
            }
        val sdp =
            BluetoothHidDeviceAppSdpSettings(
                "PTP",
                "Touchpad",
                "App",
                subclass,
                descriptor,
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
            fail("REGISTRATION_FAILED", "无法注册蓝牙触摸板服务。")
            return
        }
        mainHandler.postDelayed(
            {
                if (registrationRequestPending && sessionActive) {
                    registrationRequestPending = false
                    fail("REGISTRATION_FAILED", "注册蓝牙触摸板服务超时，请重试。")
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
        if (discoverableUntilEpochMs > System.currentTimeMillis()) {
            return true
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

    private fun ensureSession(): Boolean {
        if (!sessionActive) {
            return false
        }
        val adapter = bluetoothAdapter
        if (adapter == null) {
            fail("BLUETOOTH_UNAVAILABLE", "此设备没有可用的蓝牙适配器。")
            return false
        }
        if (!adapter.isEnabled) {
            publishState(
                "bluetoothOff",
                errorCode = "BLUETOOTH_OFF",
                message = "蓝牙已关闭，请重新启动触摸板模式。",
            )
            return false
        }
        if (!hasRequiredPermissions()) {
            publishState(
                "permissionDenied",
                errorCode = "PERMISSION_DENIED",
                message = "缺少“附近设备”权限，无法恢复蓝牙触摸板。",
            )
            return false
        }

        val host = knownBondedHost()
        pendingReconnectAfterRegistration = host != null
        if (hidDevice == null) {
            requestHidProfile()
            return true
        }
        if (!hidRegistered) {
            registrationRecoveryAttempts = 0
            registerHidApplication()
            return true
        }
        if (connectedDevice != null) {
            return true
        }
        return host?.let(::connectToHost)
            ?: if (discoverableUntilEpochMs > System.currentTimeMillis()) {
                true
            } else {
                launchDiscoverability()
            }
    }

    private fun resetKnownHostPairing(): Boolean {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            fail("BLUETOOTH_OFF", "蓝牙未开启，无法重新配对。")
            return false
        }
        if (!hasRequiredPermissions()) {
            fail("PERMISSION_DENIED", "缺少“附近设备”权限，无法重新配对。")
            return false
        }

        val host = activeHost ?: knownBondedHost()
        handshakeAttemptId++
        if (host == null) {
            clearSavedHost()
            publishState(
                "registering",
                message = "正在准备重新配对。",
            )
            mainHandler.postDelayed(
                {
                    if (sessionActive) {
                        launchDiscoverability()
                    }
                },
                300L,
            )
            return true
        }

        val accepted =
            runCatching {
                if (host.bondState == BluetoothDevice.BOND_BONDED) {
                    removeBondCompat(host)
                } else {
                    true
                }
            }.getOrElse { error ->
                fail(
                    "PAIRING_RESET_FAILED",
                    "无法解除旧配对：${error.message}",
                )
                false
            }
        if (!accepted) {
            activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            publishState(
                "repairRequired",
                hostName = deviceName(host),
                errorCode = "PAIRING_RESET_MANUAL",
                message = "系统未允许自动解除配对，请在蓝牙设置中取消当前电脑的配对。",
            )
            return false
        }

        clearSavedHost()
        discoverableUntilEpochMs = 0L
        activeHost = null
        connectedDevice = null
        currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
        resetHostNegotiatedState()
        publishState(
            "registering",
            message = "已解除旧配对，正在准备重新配对。",
        )
        mainHandler.postDelayed(
            {
                if (sessionActive && hidRegistered) {
                    launchDiscoverability()
                }
            },
            700L,
        )
        return true
    }

    private fun clearSavedHost() {
        preferences
            .edit()
            .remove(LAST_HOST_ADDRESS)
            .remove(HOST_DESCRIPTOR_FINGERPRINT)
            .remove(DISCOVERABLE_UNTIL)
            .apply()
    }

    private fun removeBondCompat(device: BluetoothDevice): Boolean =
        runCatching {
            device.javaClass
                .getMethod("removeBond")
                .invoke(device) as? Boolean == true
        }.getOrDefault(false)

    private fun waitForHostHandshake(device: BluetoothDevice) {
        if (descriptorPlan.reportProfile == null || descriptorContainsMouseCollection()) {
            return
        }
        val attemptId = ++handshakeAttemptId
        mainHandler.postDelayed(
            {
                if (attemptId == handshakeAttemptId &&
                    connectedDevice == device &&
                    inputMode == PtpInputMode.AWAITING_HOST &&
                    sessionActive
                ) {
                    markRepairRequired(
                        "PTP_HANDSHAKE_TIMEOUT",
                        "电脑没有启用精确式触摸板，请重新配对。",
                    )
                }
            },
            PTP_HANDSHAKE_TIMEOUT_MS,
        )
    }

    private fun markRepairRequired(code: String, message: String) {
        handshakeAttemptId++
        releaseCurrentInput()
        publishState(
            "repairRequired",
            hostName = connectedDevice?.let(::deviceName) ?: activeHost?.let(::deviceName),
            errorCode = code,
            message = message,
        )
    }

    private fun rememberAcceptedDescriptor(device: BluetoothDevice) {
        preferences
            .edit()
            .putString(LAST_HOST_ADDRESS, device.address)
            .putString(HOST_DESCRIPTOR_FINGERPRINT, descriptorFingerprint)
            .apply()
    }

    private fun descriptorChangedForHost(): Boolean {
        val acceptedFingerprint =
            preferences.getString(HOST_DESCRIPTOR_FINGERPRINT, null)
        return !acceptedFingerprint.isNullOrBlank() &&
            acceptedFingerprint != descriptorFingerprint
    }

    private fun hostAlreadyAcceptedDescriptor(device: BluetoothDevice): Boolean =
        preferences.getString(LAST_HOST_ADDRESS, null) == device.address &&
            preferences.getString(HOST_DESCRIPTOR_FINGERPRINT, null) ==
            descriptorFingerprint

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
            message = "正在建立蓝牙触摸板连接。",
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

    private fun switchInputMode(newMode: PtpInputMode) {
        Log.i(TAG, "Input mode ${inputMode.wireValue} -> ${newMode.wireValue}")
        if (inputMode == newMode && connectedDevice != null) {
            publishConnectedState()
            return
        }
        // Drop reports queued for the previous input mode before switching.
        reportGeneration++
        releaseCurrentInput()
        inputMode = newMode
        touchFramesBlockedUntilEmpty = true
        latestContacts = emptyList()
        previousButtonPressed = false
        if (connectedDevice != null) {
            publishConnectedState(
                if (newMode == PtpInputMode.PRECISION_TOUCHPAD) {
                    "Windows 精确式触摸板模式已启用。"
                } else {
                    "已切换到鼠标兼容模式。"
                },
            )
        } else {
            publishState("idle")
        }
    }

    private fun handleFeatureReport(reportId: Int, data: ByteArray): Boolean =
        when (reportId) {
            PtpReportIds.CONFIGURATION -> {
                val requestedMode = PrecisionTouchpadProtocol.parseInputMode(data)
                if (requestedMode == PtpInputMode.PRECISION_TOUCHPAD) {
                    handshakeAttemptId++
                    connectedDevice?.let(::rememberAcceptedDescriptor)
                    switchInputMode(PtpInputMode.PRECISION_TOUCHPAD)
                } else if (!descriptorContainsMouseCollection()) {
                    markRepairRequired(
                        "PTP_NOT_ENABLED",
                        "电脑未启用精确式触摸板，请重新配对后重试。",
                    )
                } else {
                    switchInputMode(PtpInputMode.MOUSE_FALLBACK)
                }
                true
            }
            PtpReportIds.SELECTIVE_REPORTING -> {
                val (surface, button) =
                    PrecisionTouchpadProtocol.parseSelectiveReporting(data)
                surfaceReportingEnabled = surface
                buttonReportingEnabled = button
                if (!button) {
                    previousButtonPressed = false
                }
                publishConnectedState()
                true
            }
            PtpReportIds.LATENCY_MODE -> {
                latencyMode = data.firstOrNull()?.toInt()?.and(0xff) ?: 0
                true
            }
            PtpReportIds.BUTTON_PRESS_THRESHOLD -> {
                buttonThresholdLevel =
                    PrecisionTouchpadProtocol.parseButtonThresholdLevel(data)
                publishConnectedState()
                true
            }
            PtpReportIds.HAPTIC_INTENSITY -> {
                hapticIntensityLevel =
                    PrecisionTouchpadProtocol.parseHapticIntensityLevel(data)
                publishConnectedState()
                true
            }
            PtpReportIds.CERTIFICATION -> {
                if (data.size >= 256) {
                    certificationBlob = data.copyOf(256)
                }
                true
            }
            else -> false
        }

    private fun featureReport(reportId: Int): ByteArray? =
        when (reportId) {
            PtpReportIds.CONFIGURATION ->
                byteArrayOf(
                    if (inputMode == PtpInputMode.PRECISION_TOUCHPAD) 3 else 0,
                )
            PtpReportIds.DEVICE_CAPABILITIES ->
                PrecisionTouchpadProtocol.deviceCapabilities(
                    descriptorPlan.maxContacts.coerceAtLeast(1),
                )
            PtpReportIds.CERTIFICATION -> certificationBlob.copyOf()
            PtpReportIds.SELECTIVE_REPORTING ->
                byteArrayOf(
                    (
                        (if (surfaceReportingEnabled) 0x01 else 0) or
                            (if (buttonReportingEnabled) 0x02 else 0)
                    ).toByte(),
                )
            PtpReportIds.LATENCY_MODE -> byteArrayOf(latencyMode.toByte())
            PtpReportIds.BUTTON_PRESS_THRESHOLD ->
                byteArrayOf(buttonThresholdLevel.toByte(), 0)
            PtpReportIds.HAPTIC_INTENSITY -> {
                if (supportsHaptics) {
                    byteArrayOf(hapticIntensityLevel.toByte())
                } else {
                    null
                }
            }
            PtpReportIds.HAPTIC_WAVEFORM_INFO -> {
                if (supportsHaptics) {
                    PrecisionTouchpadProtocol.hapticWaveformInfo()
                } else {
                    null
                }
            }
            else -> null
        }

    private fun inputReportFor(reportId: Int): ByteArray? =
        when (reportId) {
            0 ->
                if (protocolMode == BluetoothHidDevice.PROTOCOL_BOOT_MODE.toInt()) {
                    mouseInputReport(protocolMode, 0)
                } else {
                    null
                }
            PtpReportIds.MOUSE ->
                mouseInputReport(protocolMode, 0)
            PtpReportIds.TOUCHPAD ->
                descriptorPlan.reportProfile?.let { profile ->
                    PrecisionTouchpadProtocol.encodeTouchFrame(
                        PrecisionTouchpadProtocol.releaseFrame(
                            latestContacts,
                            latestScanTime,
                        ),
                        profile,
                    )
                }
            else -> null
        }

    private fun sendMovement(
        rawDx: Int,
        rawDy: Int,
        result: MethodChannel.Result,
    ) {
        val device = connectedDevice
        val hid = hidDevice
        if (device == null ||
            hid == null ||
            inputMode == PtpInputMode.PRECISION_TOUCHPAD
        ) {
            result.success(false)
            return
        }
        val dx = rawDx.coerceIn(-MAX_REPORT_DELTA, MAX_REPORT_DELTA)
        val dy = rawDy.coerceIn(-MAX_REPORT_DELTA, MAX_REPORT_DELTA)
        if (dx == 0 && dy == 0) {
            result.success(true)
            return
        }
        val report = mouseInputReport(protocolMode, 0, dx, dy)
        postReport(result) {
            if (connectedDevice !== device) {
                false
            } else {
                hid.sendReport(
                    device,
                    mouseReportId(),
                    report,
                )
            }
        }
    }

    private fun sendClick(buttonMask: Int, result: MethodChannel.Result) {
        val device = connectedDevice
        val hid = hidDevice
        if (device == null ||
            hid == null ||
            inputMode == PtpInputMode.PRECISION_TOUCHPAD
        ) {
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
                    mouseReportId(),
                    mouseInputReport(protocolMode, 0, buttons = buttonMask),
                )
            val up =
                hid.sendReport(
                    device,
                    mouseReportId(),
                    mouseInputReport(protocolMode, 0, buttons = 0),
                )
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

    private fun sendTouchFrame(
        call: MethodCall,
        result: MethodChannel.Result,
    ) {
        val device = connectedDevice
        val hid = hidDevice
        if (device == null || hid == null) {
            result.success(false)
            return
        }
        if (inputMode != PtpInputMode.PRECISION_TOUCHPAD) {
            result.success(true)
            return
        }
        val frame = parseTouchFrame(call)
        if (frame == null) {
            result.success(false)
            return
        }
        latestScanTime = frame.scanTime

        if (touchFramesBlockedUntilEmpty) {
            if (frame.contacts.any { it.tip }) {
                result.success(true)
                return
            }
            touchFramesBlockedUntilEmpty = false
        }

        val requestedButtonMask =
            if (buttonReportingEnabled) {
                frame.buttonMask and 0x01
            } else {
                0
            }
        val encodedContacts =
            if (surfaceReportingEnabled) {
                frame.contacts.take(descriptorPlan.maxContacts)
            } else {
                emptyList()
            }
        val reportProfile = descriptorPlan.reportProfile
        if (reportProfile == null) {
            result.success(false)
            return
        }
        latestContacts = encodedContacts
        val report =
            PrecisionTouchpadProtocol.encodeTouchFrame(
                frame.copy(
                    contacts = encodedContacts,
                    buttonMask = requestedButtonMask,
                ),
                reportProfile,
            )
        Log.v(
            TAG,
            "TOUCH_FRAME contacts=${encodedContacts.size} " +
                "scan=${frame.scanTime and 0xffff} buttons=$requestedButtonMask " +
                "data=${report.toHex()}",
        )
        postReport(result) {
            if (connectedDevice !== device) {
                return@postReport false
            }
            val sent =
                hid.sendReport(
                    device,
                    PtpReportIds.TOUCHPAD,
                    report,
                )
            Log.v(
                TAG,
                "TOUCH_FRAME_RESULT sent=$sent contacts=${encodedContacts.size}",
            )
            if (sent) {
                val pressed = (requestedButtonMask and 0x01) != 0
                if (pressed != previousButtonPressed) {
                    mainHandler.post { playDeviceButtonHaptic(pressed) }
                    previousButtonPressed = pressed
                }
            }
            sent
        }
    }

    private fun parseTouchFrame(call: MethodCall): PtpTouchFrame? {
        val rawContacts = call.argument<List<*>>("contacts") ?: return null
        val contacts =
            rawContacts.take(PrecisionTouchpadProtocol.MAX_CONTACTS).mapNotNull {
                val map = it as? Map<*, *> ?: return@mapNotNull null
                PtpContactInput(
                    contactId =
                        (map["id"] as? Number)?.toInt()
                            ?.coerceIn(0, PrecisionTouchpadProtocol.MAX_CONTACTS - 1)
                            ?: return@mapNotNull null,
                    normalizedX = (map["x"] as? Number)?.toFloat() ?: 0f,
                    normalizedY = (map["y"] as? Number)?.toFloat() ?: 0f,
                    normalizedPressure =
                        (map["pressure"] as? Number)?.toFloat() ?: 0f,
                    normalizedWidth =
                        (map["width"] as? Number)?.toFloat() ?: 0f,
                    normalizedHeight =
                        (map["height"] as? Number)?.toFloat() ?: 0f,
                    tip = map["tip"] as? Boolean ?: false,
                    confidence = map["confidence"] as? Boolean ?: true,
                )
            }
        return PtpTouchFrame(
            scanTime = (call.argument<Number>("scanTime") ?: 0).toInt() and 0xffff,
            buttonMask = (call.argument<Number>("buttonMask") ?: 0).toInt(),
            contacts = contacts,
        )
    }

    private fun mouseInputReport(
        protocol: Int,
        minimumSize: Int,
        dx: Int = 0,
        dy: Int = 0,
        buttons: Int = 0,
    ): ByteArray {
        val bootMode = protocol == BluetoothHidDevice.PROTOCOL_BOOT_MODE.toInt()
        val normalLength = if (bootMode) 3 else 4
        val length = max(normalLength, minimumSize)
        return ByteArray(length).also { report ->
            report[0] = buttons.toByte()
            report[1] = dx.toByte()
            report[2] = dy.toByte()
        }
    }

    private fun releaseCurrentInput(): Boolean {
        val device = connectedDevice ?: return false
        val hid = hidDevice ?: return false
        val sent =
            runCatching {
                if (inputMode == PtpInputMode.PRECISION_TOUCHPAD) {
                    hid.sendReport(
                        device,
                        PtpReportIds.TOUCHPAD,
                        PrecisionTouchpadProtocol.encodeTouchFrame(
                            PrecisionTouchpadProtocol.releaseFrame(
                                latestContacts,
                                latestScanTime,
                            ),
                            descriptorPlan.reportProfile ?: PtpReportProfile.FULL,
                        ),
                    )
                } else {
                    sendMouseReport(buttons = 0)
                }
            }.getOrDefault(false)
        previousButtonPressed = false
        return sent
    }

    private fun cancelTouches(): Boolean {
        val sent = releaseCurrentInput()
        if (inputMode == PtpInputMode.PRECISION_TOUCHPAD) {
            touchFramesBlockedUntilEmpty = false
        }
        return sent
    }

    private fun cancelTouches(result: MethodChannel.Result) {
        val device = connectedDevice
        val hid = hidDevice
        if (device == null || hid == null) {
            result.success(false)
            return
        }
        postReport(result) {
            if (connectedDevice !== device) {
                false
            } else {
                cancelTouches()
            }
        }
    }

    private fun sendMouseReport(
        dx: Int = 0,
        dy: Int = 0,
        buttons: Int = 0,
    ): Boolean {
        val device = connectedDevice ?: return false
        val hid = hidDevice ?: return false
        return hid.sendReport(
            device,
            mouseReportId(),
            mouseInputReport(protocolMode, 0, dx, dy, buttons),
        )
    }

    private fun mouseReportId(): Int {
        val bootMode = protocolMode == BluetoothHidDevice.PROTOCOL_BOOT_MODE.toInt()
        return if (bootMode || descriptorPlan.kind == PtpDescriptorKind.MOUSE_FALLBACK) {
            0
        } else {
            PtpReportIds.MOUSE
        }
    }

    private fun resetHostNegotiatedState() {
        inputMode = PtpInputMode.AWAITING_HOST
        protocolMode = BluetoothHidDevice.PROTOCOL_REPORT_MODE.toInt()
        surfaceReportingEnabled = true
        buttonReportingEnabled = true
        latencyMode = 0
        buttonThresholdLevel = PrecisionTouchpadProtocol.DEFAULT_BUTTON_LEVEL
        hapticIntensityLevel = PrecisionTouchpadProtocol.DEFAULT_HAPTIC_INTENSITY_LEVEL
        latestContacts = emptyList()
        latestScanTime = 0
        previousButtonPressed = false
        touchFramesBlockedUntilEmpty = true
    }

    private fun descriptorContainsMouseCollection(): Boolean =
        descriptorPlan.kind != PtpDescriptorKind.COMPACT

    private fun playDeviceButtonHaptic(pressed: Boolean) {
        if (!supportsHaptics || hapticIntensityLevel <= 0) {
            return
        }
        playHapticCommand(
            HapticCommand(
                waveform = if (pressed) HapticWaveform.PRESS else HapticWaveform.RELEASE,
                intensityLevel = hapticIntensityLevel,
                repeatCount = 0,
                retriggerPeriodMs = 0,
                cutoffTimeMs = 100,
            ),
        )
    }

    private fun playHapticCommand(command: HapticCommand) {
        if (!supportsHaptics || command.waveform == HapticWaveform.NONE) {
            return
        }
        val device = vibrator ?: return
        if (command.waveform == HapticWaveform.STOP) {
            device.cancel()
            return
        }
        if (command.intensityLevel <= 0) {
            return
        }

        val pulses =
            when (command.waveform) {
                HapticWaveform.GROW -> intArrayOf(12, 20)
                HapticWaveform.SUCCESS -> intArrayOf(10, 14, 22)
                HapticWaveform.ERROR -> intArrayOf(24, 18, 28)
                else -> intArrayOf(command.waveform.durationMs)
            }
        val repeats = (command.repeatCount + 1).coerceIn(1, 6)
        val timings = ArrayList<Long>(pulses.size * repeats * 2)
        val amplitudes = ArrayList<Int>(pulses.size * repeats * 2)
        repeat(repeats) {
            pulses.forEachIndexed { index, pulse ->
                if (index == 0) {
                    timings.add(0L)
                    amplitudes.add(0)
                }
                timings.add(pulse.toLong())
                amplitudes.add(amplitudeForLevel(command.intensityLevel))
                timings.add(
                    if (index == pulses.lastIndex) {
                        max(8, command.retriggerPeriodMs - pulse)
                            .toLong()
                    } else {
                        8L
                    },
                )
                amplitudes.add(0)
            }
        }
        val totalDuration = timings.sum().coerceAtLeast(1L)
        val cutoff =
            command.cutoffTimeMs.takeIf { it > 0 }?.toLong() ?: totalDuration
        val duration = minOf(totalDuration, cutoff)
        if (device.hasAmplitudeControl()) {
            device.vibrate(
                VibrationEffect.createWaveform(
                    timings.toLongArray(),
                    amplitudes.toIntArray(),
                    -1,
                ),
            )
        } else {
            device.vibrate(
                VibrationEffect.createOneShot(
                    duration,
                    VibrationEffect.DEFAULT_AMPLITUDE,
                ),
            )
        }
        if (duration < totalDuration) {
            mainHandler.postDelayed({ device.cancel() }, duration)
        }
    }

    private fun amplitudeForLevel(level: Int): Int =
        when (level.coerceIn(1, PrecisionTouchpadProtocol.MAX_HAPTIC_INTENSITY_LEVEL)) {
            1 -> 64
            2 -> 128
            3 -> 192
            else -> 255
        }

    private fun stopSessionInternal(
        emitIdle: Boolean,
        clearRequested: Boolean = true,
    ) {
        // Any report still queued on the sender thread must not reach the host
        // after the app has been unregistered.
        reportGeneration++
        releaseCurrentInput()
        val wasRegistered = hidRegistered
        val registeredHidDevice = hidDevice
        sessionActive = false
        if (clearRequested) {
            discoverableUntilEpochMs = 0L
            preferences.edit().putBoolean(SESSION_REQUESTED, false).apply()
            preferences.edit().remove(DISCOVERABLE_UNTIL).apply()
        }
        hidRegistered = false
        connectedDevice = null
        currentConnectionState = BluetoothProfile.STATE_DISCONNECTED
        registrationRequestPending = false
        profileRequestPending = false
        discoveryRequestPending = false
        connectionAttemptId++
        registrationRecoveryAttempts = 0
        pendingReconnectAfterRegistration = false
        descriptorPlan = createDescriptorPlan()
        resetHostNegotiatedState()
        if (wasRegistered) {
            runCatching { registeredHidDevice?.unregisterApp() }
        }
        releaseBluetoothReceiver()
        closeCurrentProfileProxy()
        clearKeepScreenOn()
        if (emitIdle) {
            publishState("idle", message = "触摸板模式已停止。")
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

    private fun knownBondedHost(): BluetoothDevice? {
        activeHost
            ?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }
            ?.let { return it }
        val address = preferences.getString(LAST_HOST_ADDRESS, null) ?: return null
        return runCatching { bluetoothAdapter?.getRemoteDevice(address) }
            .getOrNull()
            ?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }
            ?.also { activeHost = it }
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

    private fun panelDimensionsMm(): Pair<Float, Float> {
        val metrics = activity.resources.displayMetrics
        val widthMm =
            if (metrics.xdpi > 0f) {
                metrics.widthPixels / metrics.xdpi * 25.4f
            } else {
                75f
            }
        val heightMm =
            if (metrics.ydpi > 0f) {
                metrics.heightPixels / metrics.ydpi * 25.4f
            } else {
                160f
            }
        return widthMm to heightMm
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

    private fun publishConnectedState(message: String? = null) {
        publishState(
            "connected",
            hostName = connectedDevice?.let(::deviceName),
            message = message,
        )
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
            "inputMode" to inputMode.wireValue,
            "maxContacts" to descriptorPlan.maxContacts.coerceAtLeast(1),
            "supportsHaptics" to supportsHaptics,
            "buttonPressThreshold" to
                PrecisionTouchpadProtocol.buttonThresholdForLevel(
                    buttonThresholdLevel,
                ),
            "hapticIntensityLevel" to hapticIntensityLevel,
        )

    private fun ByteArray.toHex(limit: Int = 64): String =
        take(limit).joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) } +
            if (size > limit) "...(${size} bytes)" else ""

    @Suppress("DEPRECATION")
    private fun bluetoothDeviceFrom(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
}
