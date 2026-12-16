package com.smartcomm.app

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog

enum class AttachmentAction {
    GALLERY,
    CAMERA,
    VIDEO,
    DOCUMENT,
    AUDIO,
    CONTACT,
    CURRENT_LOCATION,
    LIVE_LOCATION
}

object AttachmentSheet {

    private data class SheetItem(
        val action: AttachmentAction,
        val icon: String,
        val label: String,
        val badgeColor: String
    )

    fun show(activity: Activity, onSelected: (AttachmentAction) -> Unit) {
        val dialog = BottomSheetDialog(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F131A"))
            val pad = UiHelpers.dp(activity, 18)
            setPadding(pad, UiHelpers.dp(activity, 12), pad, UiHelpers.dp(activity, 24))
        }

        val handle = View(activity).apply {
            setBackgroundColor(Color.parseColor("#303846"))
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(activity, 42),
                UiHelpers.dp(activity, 4)
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiHelpers.dp(activity, 14)
            }
        }
        root.addView(handle)

        val title = TextView(activity).apply {
            text = "Attach to Message"
            setTextColor(Color.WHITE)
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(activity, 16)
            }
        }
        root.addView(title)

        val row1 = listOf(
            SheetItem(AttachmentAction.GALLERY, "🖼", "Gallery", "#7E57C2"),
            SheetItem(AttachmentAction.CAMERA, "📷", "Camera", "#EC407A"),
            SheetItem(AttachmentAction.VIDEO, "🎬", "Video", "#AB47BC"),
            SheetItem(AttachmentAction.DOCUMENT, "📄", "Document", "#3F51B5")
        )

        val row2 = listOf(
            SheetItem(AttachmentAction.AUDIO, "🎵", "Audio", "#FB8C00"),
            SheetItem(AttachmentAction.CONTACT, "👤", "Contact", "#00ACC1"),
            SheetItem(AttachmentAction.CURRENT_LOCATION, "📍", "Location", "#0F9D58"),
            SheetItem(AttachmentAction.LIVE_LOCATION, "🔴", "Live Loc", "#E53935")
        )

        root.addView(buildRow(activity, row1) { act ->
            dialog.dismiss()
            onSelected(act)
        })
        root.addView(buildRow(activity, row2) { act ->
            dialog.dismiss()
            onSelected(act)
        })

        dialog.setContentView(root)
        dialog.show()
    }

    private fun buildRow(
        activity: Activity,
        items: List<SheetItem>,
        onClick: (AttachmentAction) -> Unit
    ): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(activity, 18)
            }
        }

        for (item in items) {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { onClick(item.action) }
            }

            val circle = TextView(activity).apply {
                text = item.icon
                textSize = 22f
                gravity = Gravity.CENTER
                background = UiHelpers.makeCircleDrawable(Color.parseColor(item.badgeColor))
                layoutParams = LinearLayout.LayoutParams(
                    UiHelpers.dp(activity, 54),
                    UiHelpers.dp(activity, 54)
                )
            }

            val lbl = TextView(activity).apply {
                text = item.label
                setTextColor(Color.parseColor("#E3E8F0"))
                textSize = 12f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = UiHelpers.dp(activity, 7)
                }
            }

            col.addView(circle)
            col.addView(lbl)
            row.addView(col)
        }

        return row
    }

    fun getDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0)?.trim()
                    if (!name.isNullOrBlank()) return name
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "Attachment" } ?: "Attachment"
    }
}