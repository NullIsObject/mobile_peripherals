package com.example.mobile_peripherals

import android.content.Intent
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    private lateinit var bluetoothMousePlugin: BluetoothMousePlugin

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        bluetoothMousePlugin =
            BluetoothMousePlugin(this, flutterEngine.dartExecutor.binaryMessenger)
        bluetoothMousePlugin.attach()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (::bluetoothMousePlugin.isInitialized) {
            bluetoothMousePlugin.onRequestPermissionsResult(requestCode, grantResults)
        }
    }

    @Deprecated("Deprecated in the Android framework")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (::bluetoothMousePlugin.isInitialized) {
            bluetoothMousePlugin.onActivityResult(requestCode, resultCode)
        }
    }

    override fun onDestroy() {
        if (::bluetoothMousePlugin.isInitialized) {
            bluetoothMousePlugin.detach()
        }
        super.onDestroy()
    }
}
