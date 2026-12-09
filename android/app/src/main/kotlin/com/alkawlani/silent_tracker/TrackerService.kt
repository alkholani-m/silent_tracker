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
import android.location.Location
import android.location.LocationManager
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
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TrackerService : Service() {

    private val CHANNEL_ID = "SilentTrackerChannel"
    private var locationDelivered = false

    private fun logEvent(message: String) {
        val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val existingLogs = prefs.getString("flutter.debug_logs", "") ?: ""
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val newEntry = "[$time] $message"
        val updatedLogs = if (existingLogs.isEmpty()) newEntry else "$newEntry\n$existingLogs"
        val trimmedLogs = updatedLogs.lines().take(35).joinToString("\n")
        prefs.edit().putString("flutter.debug_logs", trimmedLogs).apply()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        locationDelivered = false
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

        val locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val isGpsOn = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        val isNetOn = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        logEvent("حالة المزودات: GPS=${if (isGpsOn) "مفعل" else "مغلق"}, Network=${if (isNetOn) "مفعل" else "مغلق"}")

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            logEvent("خطأ صلاحيات: صلاحية الموقع غير ممنوحة!")
            if (replyToNumber.isNotEmpty()) triggerFallbackPlan(replyToNumber) else stopSelf()
            return
        }

        val fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        // طلب تحديثات نشطة لمدة 12 ثانية تجمع بين الأقمار الصناعية والأبراج والواي فاي
        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 2000L)
            .setMinUpdateIntervalMillis(1000L)
            .setMaxUpdates(5)
            .build()

        val locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation
                if (loc != null && !locationDelivered) {
                    locationDelivered = true
                    fusedLocationClient.removeLocationUpdates(this)
                    handleFoundLocation(loc, replyToNumber, false)
                }
            }
        }

        logEvent("جاري البحث النشط عن الموقع (GPS + أبراج الشبكة)...")
        fusedLocationClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())

        // مهلة 12 ثانية: إذا لم يصل موقع حي (بسبب سقف خرساني كثيف)، نلجأ لآخر موقع مخزن في النظام
        Handler(Looper.getMainLooper()).postDelayed({
            if (!locationDelivered) {
                fusedLocationClient.removeLocationUpdates(locationCallback)
                logEvent("انتهت مهلة البحث الحي (12 ثانية). فحص الذاكرة المؤقتة...")

                fusedLocationClient.lastLocation.addOnSuccessListener { lastLoc ->
                    if (!locationDelivered) {
                        locationDelivered = true
                        if (lastLoc != null) {
                            handleFoundLocation(lastLoc, replyToNumber, true)
                        } else {
                            // محاولة أخيرة عبر LocationManager التقليدي
                            val fallbackLoc = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                            if (fallbackLoc != null) {
                                handleFoundLocation(fallbackLoc, replyToNumber, true)
                            } else {
                                val battery = getBatteryLevel()
                                logEvent("فشل: لا يوجد أي موقع متاح حالياً أو مخزن في النظام.")
                                val msg = "الهاتف متصل بالشبكة لكن تعذر التقاط الموقع داخل المبنى. البطارية: $battery%"
                                if (replyToNumber.isNotEmpty()) sendSmsWithFallback(replyToNumber, msg) else stopSelf()
                            }
                        }
                    }
                }.addOnFailureListener { e ->
                    if (!locationDelivered) {
                        locationDelivered = true
                        logEvent("خطأ في قراءة الذاكرة المؤقتة: ${e.message}")
                        if (replyToNumber.isNotEmpty()) triggerFallbackPlan(replyToNumber) else stopSelf()
                    }
                }
            }
        }, 12000)
    }

    private fun handleFoundLocation(location: Location, replyToNumber: String, isCached: Boolean) {
        val battery = getBatteryLevel()
        val label = if (isCached) "آخر موقع مخزن" else "الموقع الحالي"
        val mapLink = "https://maps.google.com/?q=${location.latitude},${location.longitude}"
        val message = "$label: $mapLink\nالدقة: ${location.accuracy.toInt()}م | البطارية: $battery%"

        logEvent("نجاح ($label): ${location.latitude}, ${location.longitude} (دقة ${location.accuracy.toInt()}م)")
        if (replyToNumber.isNotEmpty()) {
            sendSmsWithFallback(replyToNumber, message)
        } else {
            stopSelf()
        }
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
                val enabled = wifiManager.setWifiEnabled(true)
                logEvent("تشغيل الواي فاي تلقائياً: ${if (enabled) "تم الطلب" else "حظره النظام (أندرويد 10+)"}")
            } else {
                logEvent("الواي فاي مفعل مسبقاً.")
            }
        } catch (e: Exception) {
            logEvent("خطأ في تشغيل الواي فاي: ${e.message}")
        }

        // 2. تنفيذ كود USSD بعد تنظيف الرقم ليصبح 9 أرقام تبدأ بـ 7
        val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val ussdTemplate = prefs.getString("flutter.ussd_template", "*555*{NUMBER}#") ?: "*555*{NUMBER}#"
        val digitsOnly = phoneNumber.filter { it.isDigit() }
        val cleanNumber = if (digitsOnly.length >= 9) digitsOnly.takeLast(9) else digitsOnly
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