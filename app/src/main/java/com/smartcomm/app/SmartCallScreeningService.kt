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
        if (ContactAndCallStore.isSavedInContacts(this, number)) {
            return
        }
        lookupCallerAsync(number)
    }

    private fun lookupCallerAsync(phoneNumber: String) {
        val apiUrl = MessageStore.getCallerApiUrl(this)
        val apiKey = MessageStore.getCallerApiKey(this)
        if (apiUrl.isBlank() || !apiUrl.startsWith("https://")) {
            return
        }

        Thread {
            try {
                val encodedPhone = URLEncoder.encode(phoneNumber, "UTF-8")
                val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
                val sep = if (apiUrl.contains("?")) "&" else "?"
                val fullUrl = if (apiKey.isNotBlank()) {
                    "${apiUrl}${sep}phone=$encodedPhone&key=$encodedKey"
                } else {
                    "${apiUrl}${sep}phone=$encodedPhone"
                }

                val conn = URL(fullUrl).openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                if (apiKey.isNotBlank()) {
                    conn.setRequestProperty("Authorization", "Bearer $apiKey")
                    conn.setRequestProperty("X-API-Key", apiKey)
                }
                if (conn.responseCode !in 200..299) return@Thread

                val body = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(body)
                val callerName = json.optString("name")
                    .ifBlank { json.optString("caller_name") }
                    .trim()

                if (callerName.isNotBlank()) {
                    showCallerNotification(phoneNumber, callerName)
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun showCallerNotification(number: String, name: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "smartcomm_caller_id"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "SmartComm Caller ID",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle(name)
            .setContentText("SmartComm ID: $number")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(number.hashCode(), notification)
    }
}