package com.alkawlani.silent_tracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource

class TrackerService : Service() {

    private val CHANNEL_ID = "SilentTrackerChannel"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("خدمة النظام نشطة")
            .setContentText("جاري تحديث حالة الجهاز...")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        startForeground(101, notification)

        val sender = intent?.getStringExtra("sender") ?: ""
        if (sender.isNotEmpty()) {
            executeTrackingSequence(sender)
        } else {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun executeTrackingSequence(replyToNumber: String) {
        // 1. محاولة تفعيل الـ GPS تلقائياً (يعمل إذا تم منح WRITE_SECURE_SETTINGS عبر ADB)
        enableGpsSilently()

        val fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        val cancellationToken = CancellationTokenSource()

        // انتظار 4 ثوانٍ لضمان استقرار شريحة الـ GPS بعد تشغيلها
        Handler(Looper.getMainLooper()).postDelayed({
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancellationToken.token)
                    .addOnSuccessListener { location ->
                        if (location != null) {
                            val battery = getBatteryLevel()
                            val mapLink = "https://maps.google.com/?q=${location.latitude},${location.longitude}"
                            val message = "الموقع: $mapLink\nالبطارية: $battery%"
                            sendSmsWithFallback(replyToNumber, message)
                        } else {
                            // إذا تعذر التقاط إشارة GPS جديدة، نأخذ آخر موقع معروف
                            fusedLocationClient.lastLocation.addOnSuccessListener { lastLoc ->
                                val battery = getBatteryLevel()
                                val msg = if (lastLoc != null) {
                                    "آخر موقع مسجل: https://maps.google.com/?q=${lastLoc.latitude},${lastLoc.longitude}\nالبطارية: $battery%"
                                } else {
                                    "الهاتف متصل بالشبكة لكن تعذر التقاط GPS. البطارية: $battery%"
                                }
                                sendSmsWithFallback(replyToNumber, msg)
                            }
                        }
                    }
                    .addOnFailureListener {
                        triggerFallbackPlan(replyToNumber)
                    }
            } else {
                triggerFallbackPlan(replyToNumber)
            }
        }, 4000)
    }

    private fun sendSmsWithFallback(phoneNumber: String, message: String) {
        val SENT_ACTION = "SMS_SENT_ACTION"

        val sentReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                try {
                    unregisterReceiver(this)
                } catch (_: Exception) {}

                if (resultCode == Activity.RESULT_OK) {
                    // تم إرسال SMS بنجاح (يوجد رصيد)
                    stopSelf()
                } else {
                    // فشل إرسال SMS (غالباً الرصيد صفر) -> الانتقال فوراً للخطة البديلة (USSD + Wi-Fi)
                    triggerFallbackPlan(phoneNumber)
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(sentReceiver, IntentFilter(SENT_ACTION), Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(sentReceiver, IntentFilter(SENT_ACTION))
        }

        val sentPI = PendingIntent.getBroadcast(
            this, 0, Intent(SENT_ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            smsManager.sendTextMessage(phoneNumber, null, message, sentPI, null)
        } catch (e: Exception) {
            try { unregisterReceiver(sentReceiver) } catch (_: Exception) {}
            triggerFallbackPlan(phoneNumber)
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerFallbackPlan(phoneNumber: String) {
        // أ) تشغيل الواي فاي للبحث عن أي شبكة محفوظة أو مفتوحة
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (!wifiManager.isWifiEnabled) {
                @Suppress("DEPRECATION")
                wifiManager.isWifiEnabled = true
            }
        } catch (_: Exception) {}

        // ب) تنفيذ كود USSD "كلمني" المجاني في يمن موبايل لإعلامك أن الهاتف حي ومتصل بالشبكة
        val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val ussdTemplate = prefs.getString("flutter.ussd_template", "*123*{NUMBER}#") ?: "*123*{NUMBER}#"
        
        // تنظيف الرقم ليصبح محلياً (9 أرقام تبدأ بـ 7)
        val cleanNumber = phoneNumber.replace("+967", "").replace("00967", "").trim()
        val ussdCode = ussdTemplate.replace("{NUMBER}", cleanNumber)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
            
            val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            telephonyManager.sendUssdRequest(ussdCode, object : TelephonyManager.UssdResponseCallback() {
                override fun onReceiveUssdResponse(telephonyManager: TelephonyManager, request: String, response: CharSequence) {
                    stopSelf()
                }
                override fun onReceiveUssdResponseFailed(telephonyManager: TelephonyManager, request: String, failureCode: Int) {
                    stopSelf()
                }
            }, Handler(Looper.getMainLooper()))
        } else {
            stopSelf()
        }
    }

    private fun enableGpsSilently() {
        try {
            Settings.Secure.putInt(
                contentResolver,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_HIGH_ACCURACY
            )
        } catch (_: Exception) {
            // يتطلب تفعيل WRITE_SECURE_SETTINGS عبر ADB
        }
    }

    private fun getBatteryLevel(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Background Sync Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}