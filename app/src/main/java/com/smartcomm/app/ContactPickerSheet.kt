package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

object ContactPickerSheet {

    fun showMultiSelect(
        activity: Activity,
        title: String = "Select Group Contacts",
        preselectedNumbers: Collection<String> = emptyList(),
        onConfirmed: (List<String>) -> Unit
    ) {
        val dialog = BottomSheetDialog(activity)
        val allContacts = ContactAndCallStore.getAllContacts(activity)
        val filtered = allContacts.toMutableList()

        // Map normalizedKey -> actual phone number so selections persist while searching
        val selectedMap = LinkedHashMap<String, String>()
        for (num in preselectedNumbers) {
            val clean = num.trim()
            if (clean.isNotBlank()) {
                selectedMap[ContactAndCallStore.normalizeNumber(clean)] = clean
            }
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F131A"))
            val pad = UiHelpers.dp(activity, 16)
            setPadding(pad, UiHelpers.dp(activity, 12), pad, UiHelpers.dp(activity, 16))
        }

        val handle = View(activity).apply {
            setBackgroundColor(Color.parseColor("#303846"))
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(activity, 42),
                UiHelpers.dp(activity, 4)
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiHelpers.dp(activity, 12)
            }
        }
        root.addView(handle)

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(activity, 10)
            }
        }

        val tvTitle = TextView(activity).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnAddManual = TextView(activity).apply {
            text = "+ Manual #"
            setTextColor(Color.parseColor("#90CAF9"))
            textSize = 12f
            background = UiHelpers.makeRoundedDrawable(activity, Color.parseColor("#182538"), 14)
            setPadding(
                UiHelpers.dp(activity, 10),
                UiHelpers.dp(activity, 6),
                UiHelpers.dp(activity, 10),
                UiHelpers.dp(activity, 6)
            )
        }
        headerRow.addView(tvTitle)
        headerRow.addView(btnAddManual)
        root.addView(headerRow)

        val etSearch = EditText(activity).apply {
            hint = "Search contacts by name or number..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8A94A6"))
            textSize = 14f
            isSingleLine = true
            background = UiHelpers.makeRoundedDrawable(activity, Color.parseColor("#1A1F29"), 14)
            setPadding(
                UiHelpers.dp(activity, 14),
                UiHelpers.dp(activity, 10),
                UiHelpers.dp(activity, 14),
                UiHelpers.dp(activity, 10)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                UiHelpers.dp(activity, 44)
            ).apply {
                bottomMargin = UiHelpers.dp(activity, 8)
            }
        }
        root.addView(etSearch)

        val barRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(activity, 8)
            }
        }

        val tvCount = TextView(activity).apply {
            setTextColor(Color.parseColor("#4FC3F7"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnSelectVisible = TextView(activity).apply {
            text = "Select All"
            setTextColor(Color.parseColor("#C5CEDB"))
            textSize = 12f
            setPadding(UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 4), UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 4))
        }

        val btnClear = TextView(activity).apply {
            text = "Clear"
            setTextColor(Color.parseColor("#EF9A9A"))
            textSize = 12f
            setPadding(UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 4), 0, UiHelpers.dp(activity, 4))
        }

        barRow.addView(tvCount)
        barRow.addView(btnSelectVisible)
        barRow.addView(btnClear)
        root.addView(barRow)

        val btnConfirm = TextView(activity).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(activity, Color.parseColor("#1D6BFF"), 14)
            val pad = UiHelpers.dp(activity, 13)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiHelpers.dp(activity, 10)
            }
        }

        fun updateCounts() {
            val count = selectedMap.size
            tvCount.text = "${filtered.size} contacts shown  •  $count selected"
            btnConfirm.text = if (count > 0) "Confirm Selection ($count)" else "Confirm Selection"
        }

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = filtered.size
            override fun getItem(position: Int): ContactEntry = filtered[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val entry = filtered[position]
                val key = ContactAndCallStore.normalizeNumber(entry.number)
                val isChecked = selectedMap.containsKey(key)

                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(
                        UiHelpers.dp(activity, 4),
                        UiHelpers.dp(activity, 9),
                        UiHelpers.dp(activity, 4),
                        UiHelpers.dp(activity, 9)
                    )
                }

                val cb = CheckBox(activity).apply {
                    this.isChecked = isChecked
                    isFocusable = false
                    isClickable = false
                }

                val avatar = TextView(activity).apply {
                    text = UiHelpers.initialFor(entry.name)
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    gravity = Gravity.CENTER
                    background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(entry.name))
                    layoutParams = LinearLayout.LayoutParams(
                        UiHelpers.dp(activity, 40),
                        UiHelpers.dp(activity, 40)
                    ).apply {
                        marginStart = UiHelpers.dp(activity, 6)
                    }
                }

                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = UiHelpers.dp(activity, 12)
                    }
                }

                val tvName = TextView(activity).apply {
                    text = entry.name
                    setTextColor(Color.WHITE)
                    textSize = 15f
                    isSingleLine = true
                }
                val tvNum = TextView(activity).apply {
                    text = entry.number
                    setTextColor(Color.parseColor("#8A94A6"))
                    textSize = 12f
                    isSingleLine = true
                }
                info.addView(tvName)
                info.addView(tvNum)

                row.addView(cb)
                row.addView(avatar)
                row.addView(info)

                row.setOnClickListener {
                    if (selectedMap.containsKey(key)) {
                        selectedMap.remove(key)
                        cb.isChecked = false
                    } else {
                        selectedMap[key] = entry.number
                        cb.isChecked = true
                    }
                    updateCounts()
                }

                return row
            }
        }

        val listHeight = (activity.resources.displayMetrics.heightPixels * 0.52f).toInt()
        val listView = ListView(activity).apply {
            this.adapter = adapter
            dividerHeight = 1
            isNestedScrollingEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                listHeight
            )
        }

        if (allContacts.isEmpty()) {
            val emptyTv = TextView(activity).apply {
                text = "No saved contacts found. Grant Contacts permission or tap '+ Manual #' above."
                setTextColor(Color.parseColor("#8A94A6"))
                gravity = Gravity.CENTER
                textSize = 13f
                setPadding(0, UiHelpers.dp(activity, 24), 0, UiHelpers.dp(activity, 24))
            }
            root.addView(emptyTv)
        } else {
            root.addView(listView)
        }
        root.addView(btnConfirm)

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim().orEmpty()
                val qDigits = q.filter { it.isDigit() }
                filtered.clear()
                if (q.isBlank()) {
                    filtered.addAll(allContacts)
                } else {
                    filtered.addAll(
                        allContacts.filter {
                            it.name.contains(q, ignoreCase = true) ||
                                it.number.contains(q, ignoreCase = true) ||
                                (qDigits.isNotBlank() && it.number.filter { d -> d.isDigit() }.contains(qDigits))
                        }
                    )
                }
                adapter.notifyDataSetChanged()
                updateCounts()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnSelectVisible.setOnClickListener {
            for (entry in filtered) {
                selectedMap[ContactAndCallStore.normalizeNumber(entry.number)] = entry.number
            }
            adapter.notifyDataSetChanged()
            updateCounts()
        }

        btnClear.setOnClickListener {
            selectedMap.clear()
            adapter.notifyDataSetChanged()
            updateCounts()
        }

        btnAddManual.setOnClickListener {
            val etNum = EditText(activity).apply {
                hint = "Phone number (e.g. +2557...)"
                inputType = InputType.TYPE_CLASS_PHONE
            }
            AlertDialog.Builder(activity)
                .setTitle("Add Unsaved Number")
                .setView(etNum)
                .setPositiveButton("Add") { _, _ ->
                    val num = etNum.text.toString().trim()
                    if (num.isNotBlank()) {
                        selectedMap[ContactAndCallStore.normalizeNumber(num)] = num
                        updateCounts()
                        Toast.makeText(activity, "Added $num", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        btnConfirm.setOnClickListener {
            if (selectedMap.isEmpty()) {
                Toast.makeText(activity, "Tick at least one contact first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            onConfirmed(selectedMap.values.toList())
        }

        updateCounts()
        dialog.setContentView(root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }

    fun showSingleSelect(
        activity: Activity,
        title: String = "Select Contact to Share",
        onSelected: (ContactEntry) -> Unit
    ) {
        val dialog = BottomSheetDialog(activity)
        val allContacts = ContactAndCallStore.getAllContacts(activity)
        val filtered = allContacts.toMutableList()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F131A"))
            val pad = UiHelpers.dp(activity, 16)
            setPadding(pad, UiHelpers.dp(activity, 12), pad, UiHelpers.dp(activity, 16))
        }

        val handle = View(activity).apply {
            setBackgroundColor(Color.parseColor("#303846"))
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(activity, 42),
                UiHelpers.dp(activity, 4)
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiHelpers.dp(activity, 12)
            }
        }
        root.addView(handle)

        val tvTitle = TextView(activity).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(activity, 10)
            }
        }
        root.addView(tvTitle)

        val etSearch = EditText(activity).apply {
            hint = "Search contacts..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8A94A6"))
            textSize = 14f
            isSingleLine = true
            background = UiHelpers.makeRoundedDrawable(activity, Color.parseColor("#1A1F29"), 14)
            setPadding(
                UiHelpers.dp(activity, 14),
                UiHelpers.dp(activity, 10),
                UiHelpers.dp(activity, 14),
                UiHelpers.dp(activity, 10)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                UiHelpers.dp(activity, 44)
            ).apply {
                bottomMargin = UiHelpers.dp(activity, 10)
            }
        }
        root.addView(etSearch)

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = filtered.size
            override fun getItem(position: Int): ContactEntry = filtered[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val entry = filtered[position]
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(
                        UiHelpers.dp(activity, 4),
                        UiHelpers.dp(activity, 10),
                        UiHelpers.dp(activity, 4),
                        UiHelpers.dp(activity, 10)
                    )
                    setOnClickListener {
                        dialog.dismiss()
                        onSelected(entry)
                    }
                }

                val avatar = TextView(activity).apply {
                    text = UiHelpers.initialFor(entry.name)
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    gravity = Gravity.CENTER
                    background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(entry.name))
                    layoutParams = LinearLayout.LayoutParams(
                        UiHelpers.dp(activity, 42),
                        UiHelpers.dp(activity, 42)
                    )
                }

                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = UiHelpers.dp(activity, 12)
                    }
                }

                val tvName = TextView(activity).apply {
                    text = entry.name
                    setTextColor(Color.WHITE)
                    textSize = 15f
                    isSingleLine = true
                }
                val tvNum = TextView(activity).apply {
                    text = entry.number
                    setTextColor(Color.parseColor("#8A94A6"))
                    textSize = 12f
                    isSingleLine = true
                }
                info.addView(tvName)
                info.addView(tvNum)

                row.addView(avatar)
                row.addView(info)
                return row
            }
        }

        val listHeight = (activity.resources.displayMetrics.heightPixels * 0.55f).toInt()
        val listView = ListView(activity).apply {
            this.adapter = adapter
            dividerHeight = 1
            isNestedScrollingEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                listHeight
            )
        }

        if (allContacts.isEmpty()) {
            val emptyTv = TextView(activity).apply {
                text = "No contacts available. Check Contacts permission."
                setTextColor(Color.parseColor("#8A94A6"))
                gravity = Gravity.CENTER
                textSize = 13f
                setPadding(0, UiHelpers.dp(activity, 24), 0, UiHelpers.dp(activity, 24))
            }
            root.addView(emptyTv)
        } else {
            root.addView(listView)
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim().orEmpty()
                val qDigits = q.filter { it.isDigit() }
                filtered.clear()
                if (q.isBlank()) {
                    filtered.addAll(allContacts)
                } else {
                    filtered.addAll(
                        allContacts.filter {
                            it.name.contains(q, ignoreCase = true) ||
                                it.number.contains(q, ignoreCase = true) ||
                                (qDigits.isNotBlank() && it.number.filter { d -> d.isDigit() }.contains(qDigits))
                        }
                    )
                }
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        dialog.setContentView(root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }
}