package com.alkawlani.silent_tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
            val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            val secretWord = prefs.getString("flutter.secret_word", "وينك") ?: "وينك"
            val trustedNumber = prefs.getString("flutter.trusted_number", "") ?: ""

            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            for (sms in messages) {
                val sender = sms.originatingAddress ?: ""
                val body = sms.messageBody ?: ""

                // التحقق من الكلمة السرية (والتحقق من الرقم الموثوق إذا تم تحديده)
                val isKeywordMatch = body.trim().contains(secretWord.trim(), ignoreCase = true)
                val isSenderMatch = trustedNumber.isEmpty() || sender.endsWith(trustedNumber.takeLast(9))

                if (isKeywordMatch && isSenderMatch) {
                    val serviceIntent = Intent(context, TrackerService::class.java).apply {
                        putExtra("sender", sender)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                    break
                }
            }
        }
    }
}