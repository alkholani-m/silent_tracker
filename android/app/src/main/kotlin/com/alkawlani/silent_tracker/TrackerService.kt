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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TrackerService : Service() {

    private val CHANNEL_ID = "SilentTrackerChannel"

    private fun logEvent(message: String) {
        val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val existingLogs = prefs.getString("flutter.debug_logs", "") ?: ""
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val newEntry = "[$time] $message"
        val updatedLogs = if (existingLogs.isEmpty()) newEntry else "$newEntry\n$existingLogs"
        // الاحتفاظ بآخر 30 سطراً فقط
        val trimmedLogs = updatedLogs.lines().take(30).joinToString("\n")
        prefs.edit().putString("flutter.debug_logs", trimmedLogs).apply()
    }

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
        val isTest = intent?.getBooleanExtra("is_test", false) ?: false

        if (isTest) {
            logEvent("--- بدء اختبار يدوي للتتبع ---")
            val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            val testTarget = prefs.getString("flutter.trusted_number", "") ?: ""
            if (testTarget.isEmpty()) {
                logEvent("تنبيه: لم يتم تحديد رقم موثوق، سيتم اختبار GPS فقط.")
            }
            executeTrackingSequence(testTarget)
        } else if (sender.isNotEmpty()) {
            logEvent("تم استلام أمر استغاثة من: $sender")
            executeTrackingSequence(sender)
        } else {
            logEvent("خطأ: تم تشغيل الخدمة بدون رقم مُرسِل.")
            stopSelf()
        }

        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun executeTrackingSequence(replyToNumber: String) {
        enableGpsSilently()

        val fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        val cancellationToken = CancellationTokenSource()

        Handler(Looper.getMainLooper()).postDelayed({
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                logEvent("جاري طلب إحداثيات GPS...")
                fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancellationToken.token)
                    .addOnSuccessListener { location ->
                        if (location != null) {
                            val battery = getBatteryLevel()
                            val mapLink = "https://maps.google.com/?q=${location.latitude},${location.longitude}"
                            val message = "الموقع: $mapLink\nالبطارية: $battery%"
                            logEvent("نجاح GPS: ${location.latitude}, ${location.longitude} (بطارية $battery%)")
                            if (replyToNumber.isNotEmpty()) {
                                sendSmsWithFallback(replyToNumber, message)
                            } else {
                                stopSelf()
                            }
                        } else {
                            logEvent("فشل GPS المباشر (null)، محاولة جلب آخر موقع مخزن...")
                            fusedLocationClient.lastLocation.addOnSuccessListener { lastLoc ->
                                val battery = getBatteryLevel()
                                if (lastLoc != null) {
                                    val msg = "آخر موقع مسجل: https://maps.google.com/?q=${lastLoc.latitude},${lastLoc.longitude}\nالبطارية: $battery%"
                                    logEvent("تم جلب آخر موقع مخزن: ${lastLoc.latitude}, ${lastLoc.longitude}")
                                    if (replyToNumber.isNotEmpty()) sendSmsWithFallback(replyToNumber, msg) else stopSelf()
                                } else {
                                    logEvent("خطأ: لا يوجد أي موقع مخزن في ذاكرة النظام.")
                                    val msg = "الهاتف متصل بالشبكة لكن تعذر التقاط GPS. البطارية: $battery%"
                                    if (replyToNumber.isNotEmpty()) sendSmsWithFallback(replyToNumber, msg) else stopSelf()
                                }
                            }.addOnFailureListener { e ->
                                logEvent("خطأ في lastLocation: ${e.message}")
                                if (replyToNumber.isNotEmpty()) triggerFallbackPlan(replyToNumber) else stopSelf()
                            }
                        }
                    }
                    .addOnFailureListener { e ->
                        logEvent("خطأ فادح في GPS: ${e.message}")
                        if (replyToNumber.isNotEmpty()) triggerFallbackPlan(replyToNumber) else stopSelf()
                    }
            } else {
                logEvent("خطأ صلاحيات: صلاحية ACCESS_FINE_LOCATION غير ممنوحة!")
                if (replyToNumber.isNotEmpty()) triggerFallbackPlan(replyToNumber) else stopSelf()
            }
        }, 4000)
    }

    private fun sendSmsWithFallback(phoneNumber: String, message: String) {
        logEvent("محاولة إرسال SMS إلى $phoneNumber...")
        val SENT_ACTION = "SMS_SENT_ACTION"

        val sentReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                try {
                    unregisterReceiver(this)
                } catch (_: Exception) {}

                if (resultCode == Activity.RESULT_OK) {
                    logEvent("نجاح: تم إرسال رسالة SMS بالموقع بنجاح.")
                    stopSelf()
                } else {
                    val reason = when (resultCode) {
                        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "فشل عام (غالباً لا يوجد رصيد)"
                        SmsManager.RESULT_ERROR_NO_SERVICE -> "لا توجد تغطية شبكة"
                        SmsManager.RESULT_ERROR_NULL_PDU -> "خطأ PDU"
                        SmsManager.RESULT_ERROR_RADIO_OFF -> "وضع الطيران مفعل"
                        else -> "رمز الخطأ: $resultCode"
                    }
                    logEvent("فشل إرسال SMS ($reason). التحويل للخطة البديلة...")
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
            logEvent("استثناء عند إرسال SMS: ${e.message}")
            try { unregisterReceiver(sentReceiver) } catch (_: Exception) {}
            triggerFallbackPlan(phoneNumber)
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerFallbackPlan(phoneNumber: String) {
        // 1. محاولة تشغيل الواي فاي
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (!wifiManager.isWifiEnabled) {
                @Suppress("DEPRECATION")
                val enabled = wifiManager.isWifiEnabled = true
                logEvent("تشغيل الواي فاي تلقائياً: ${if (enabled) "تم الطلب" else "حظره النظام (أندرويد 10+)"}")
            } else {
                logEvent("الواي فاي مفعل مسبقاً.")
            }
        } catch (e: Exception) {
            logEvent("خطأ في تشغيل الواي فاي: ${e.message}")
        }

        // 2. تنفيذ كود USSD
        val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val ussdTemplate = prefs.getString("flutter.ussd_template", "*123*{NUMBER}#") ?: "*123*{NUMBER}#"
        val cleanNumber = phoneNumber.replace("+967", "").replace("00967", "").trim()
        val ussdCode = ussdTemplate.replace("{NUMBER}", cleanNumber)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {

            logEvent("جاري طلب كود USSD: $ussdCode")
            val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            telephonyManager.sendUssdRequest(ussdCode, object : TelephonyManager.UssdResponseCallback() {
                override fun onReceiveUssdResponse(telephonyManager: TelephonyManager, request: String, response: CharSequence) {
                    logEvent("نجاح USSD - رد الشبكة: $response")
                    stopSelf()
                }
                override fun onReceiveUssdResponseFailed(telephonyManager: TelephonyManager, request: String, failureCode: Int) {
                    logEvent("فشل USSD - رمز الخطأ: $failureCode")
                    stopSelf()
                }
            }, Handler(Looper.getMainLooper()))
        } else {
            logEvent("خطأ صلاحيات: صلاحية CALL_PHONE غير ممنوحة لتنفيذ USSD!")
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
            logEvent("تم تفعيل GPS عبر صلاحية النظام.")
        } catch (e: SecurityException) {
            logEvent("تنبيه: تعذر تشغيل GPS تلقائياً (صلاحية ADB غير مفعلة).")
        } catch (e: Exception) {
            logEvent("خطأ غير متوقع في GPS: ${e.message}")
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