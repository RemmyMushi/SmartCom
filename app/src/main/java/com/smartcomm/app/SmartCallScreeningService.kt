package com.smartcomm.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

@RequiresApi(Build.VERSION_CODES.Q)
class SmartCallScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        val response = CallResponse.Builder()
            .setDisallowCall(false)
            .setRejectCall(false)
            .setSkipCallLog(false)
            .setSkipNotification(false)
            .build()
        respondToCall(callDetails, response)

        val number = callDetails.handle?.schemeSpecificPart ?: return
        lookupCallerAsync(number)
    }

    private fun lookupCallerAsync(phoneNumber: String) {
        val apiUrl = MessageStore.getCallerApiUrl(this)
        val apiKey = MessageStore.getCallerApiKey(this)
        if (apiUrl.isBlank()) {
            showCallerNotification(phoneNumber, "Incoming Call (Set Caller ID API in SmartComm)")
            return
        }

        Thread {
            try {
                val encoded = URLEncoder.encode(phoneNumber, "UTF-8")
                val fullUrl = if (apiUrl.contains("?")) "$apiUrl&phone=$encoded" else "$apiUrl?phone=$encoded"
                val conn = URL(fullUrl).openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                if (apiKey.isNotBlank()) {
                    conn.setRequestProperty("Authorization", "Bearer $apiKey")
                    conn.setRequestProperty("X-API-Key", apiKey)
                }
                val body = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(body)
                val callerName = json.optString("name")
                    .ifBlank { json.optString("caller_name") }
                    .ifBlank { "Unknown Caller" }
                showCallerNotification(phoneNumber, callerName)
            } catch (_: Exception) {
                showCallerNotification(phoneNumber, "Incoming Call")
            }
        }.start()
    }

    private fun showCallerNotification(number: String, name: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "smartcomm_caller_id"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, "SmartComm Caller ID", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle(name)
            .setContentText("Caller: $number")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(number.hashCode(), notification)
    }
}