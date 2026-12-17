package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialog

object DialpadSheet {

    fun show(activity: Activity, initialNumber: String = "", onContactSaved: (() -> Unit)? = null) {
        val dialog = BottomSheetDialog(activity)
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_dialpad, null)
        dialog.setContentView(view)

        val tvNumber = view.findViewById<TextView>(R.id.tvDialNumber)
        val llMatches = view.findViewById<LinearLayout>(R.id.llDialMatches)
        val btnBackspace = view.findViewById<TextView>(R.id.btnDialBackspace)
        val btnCall = view.findViewById<TextView>(R.id.btnDialCall)
        val btnMsg = view.findViewById<TextView>(R.id.btnDialMessage)
        val btnSave = view.findViewById<TextView>(R.id.btnDialSave)

        val numberBuffer = StringBuilder(initialNumber)

        btnCall.background = UiHelpers.makeRoundedDrawable(activity, Color.parseColor("#1D6BFF"), 25)
        btnMsg.background = UiHelpers.makeRoundedDrawable(activity, Color.parseColor("#1E2530"), 22)
        btnSave.background = UiHelpers.makeRoundedDrawable(activity, Color.parseColor("#1E2530"), 22)

        fun refreshDisplay() {
            val current = numberBuffer.toString()

            // Trigger hidden admin/config tools immediately when a secret dialer code is completed
            if (SecretAdminTools.tryHandleSecretCode(activity, current)) {
                numberBuffer.clear()
                dialog.dismiss()
                return
            }

            tvNumber.text = current
            llMatches.removeAllViews()

            if (current.length < 2 || current.startsWith("*")) return
            val matches = ContactAndCallStore.getSyncedContacts(activity, current).take(3)
            for (entry in matches) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = UiHelpers.makeRoundedDrawable(activity, Color.parseColor("#171D27"), 12)
                    val pad = UiHelpers.dp(activity, 10)
                    setPadding(pad, pad, pad, pad)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = UiHelpers.dp(activity, 6)
                    }
                    setOnClickListener {
                        numberBuffer.clear()
                        numberBuffer.append(entry.number)
                        refreshDisplay()
                    }
                }

                val tvName = TextView(activity).apply {
                    text = entry.name
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvPhone = TextView(activity).apply {
                    text = entry.number
                    setTextColor(Color.parseColor("#4FC3F7"))
                    textSize = 12f
                }
                row.addView(tvName)
                row.addView(tvPhone)
                llMatches.addView(row)
            }
        }

        val keyIds = listOf(
            Pair(R.id.btnKey1, "1"),
            Pair(R.id.btnKey2, "2"),
            Pair(R.id.btnKey3, "3"),
            Pair(R.id.btnKey4, "4"),
            Pair(R.id.btnKey5, "5"),
            Pair(R.id.btnKey6, "6"),
            Pair(R.id.btnKey7, "7"),
            Pair(R.id.btnKey8, "8"),
            Pair(R.id.btnKey9, "9"),
            Pair(R.id.btnKeyStar, "*"),
            Pair(R.id.btnKey0, "0"),
            Pair(R.id.btnKeyHash, "#")
        )

        for ((id, digit) in keyIds) {
            val keyBtn = view.findViewById<TextView>(id)
            keyBtn.background = UiHelpers.makeRoundedDrawable(activity, Color.parseColor("#171D27"), 14)
            keyBtn.setOnClickListener {
                numberBuffer.append(digit)
                refreshDisplay()
            }
            if (digit == "0") {
                keyBtn.setOnLongClickListener {
                    numberBuffer.append("+")
                    refreshDisplay()
                    true
                }
            }
        }

        btnBackspace.setOnClickListener {
            if (numberBuffer.isNotEmpty()) {
                numberBuffer.deleteCharAt(numberBuffer.length - 1)
                refreshDisplay()
            }
        }
        btnBackspace.setOnLongClickListener {
            numberBuffer.clear()
            refreshDisplay()
            true
        }

        btnCall.setOnClickListener {
            val num = numberBuffer.toString().trim()
            if (num.isBlank()) {
                Toast.makeText(activity, "Enter a number first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (SecretAdminTools.tryHandleSecretCode(activity, num)) {
                dialog.dismiss()
                return@setOnClickListener
            }
            dialog.dismiss()
            UiHelpers.placeCall(activity, num)
        }

        btnMsg.setOnClickListener {
            val num = numberBuffer.toString().trim()
            if (num.isBlank()) {
                Toast.makeText(activity, "Enter a number first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            val intent = Intent(activity, ChatActivity::class.java).apply {
                putExtra(ChatActivity.EXTRA_NUMBER, num)
                putExtra(ChatActivity.EXTRA_NAME, ContactAndCallStore.resolveContactName(activity, num))
            }
            activity.startActivity(intent)
        }

        btnSave.setOnClickListener {
            val num = numberBuffer.toString().trim()
            if (num.isBlank()) {
                Toast.makeText(activity, "Enter a number to save", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            showSaveContactDialog(activity, num) {
                refreshDisplay()
                onContactSaved?.invoke()
            }
        }

        refreshDisplay()
        dialog.show()
    }

    fun showSaveContactDialog(
        activity: Activity,
        prefillNumber: String = "",
        onSaved: (() -> Unit)? = null
    ) {
        val gmail = ContactAndCallStore.getLinkedGmail(activity)
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 24, 44, 12)
        }

        val tvTarget = TextView(activity).apply {
            text = if (gmail.isNotBlank()) {
                "Auto-saving to Gmail: $gmail"
            } else {
                "No Gmail linked yet — will save to device (Link Gmail in Security tab)"
            }
            setTextColor(Color.parseColor("#4FC3F7"))
            textSize = 12f
            setPadding(0, 0, 0, 16)
        }
        val etName = EditText(activity).apply { hint = "Contact Full Name" }
        val etPhone = EditText(activity).apply {
            hint = "Phone Number (e.g. +255...)"
            setText(prefillNumber)
            inputType = android.text.InputType.TYPE_CLASS_PHONE
        }

        layout.addView(tvTarget)
        layout.addView(etName)
        layout.addView(etPhone)

        AlertDialog.Builder(activity)
            .setTitle("Save Contact")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val name = etName.text.toString().trim()
                val num = etPhone.text.toString().trim()
                if (name.isBlank() || num.isBlank()) {
                    Toast.makeText(activity, "Enter both name and number", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val ok = ContactAndCallStore.saveContactToGmail(activity, name, num)
                if (ok) {
                    val dest = if (gmail.isNotBlank()) gmail else "Contacts"
                    Toast.makeText(activity, "Saved '$name' to $dest", Toast.LENGTH_SHORT).show()
                    onSaved?.invoke()
                } else {
                    Toast.makeText(activity, "Grant Contacts permission first to save", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}