package com.syncjam.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Pure-framework fallback screen (uses zero AppCompat/WebView/GeckoView) that captures
 * and displays unexpected crash stack traces so users can copy and share them.
 */
class CrashReportActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val report = intent?.getStringExtra(EXTRA_CRASH_TEXT)
            ?: SyncJamApplication.consumeLastCrash(this)
            ?: "Unknown error occurred."

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0C10"))
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad * 2, pad, pad)
        }

        val title = TextView(this).apply {
            text = "SyncJam hit an unexpected error"
            setTextColor(Color.parseColor("#F3F4F6"))
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        }

        val hint = TextView(this).apply {
            text = "Copy these details and send them so we can fix this device issue:"
            setTextColor(Color.parseColor("#9CA3AF"))
            textSize = 13f
            setPadding(0, 12, 0, 20)
        }

        val copyBtn = Button(this).apply {
            text = "Copy Crash Details"
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SyncJam Crash", report))
                Toast.makeText(this@CrashReportActivity, "Copied crash details", Toast.LENGTH_SHORT).show()
            }
        }

        val retryBtn = Button(this).apply {
            text = "Reopen SyncJam"
            setOnClickListener {
                val reopen = Intent(this@CrashReportActivity, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                startActivity(reopen)
                finish()
            }
        }

        val logScroll = ScrollView(this).apply {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            lp.topMargin = 20
            layoutParams = lp
            setBackgroundColor(Color.parseColor("#141720"))
            setPadding(24, 24, 24, 24)
        }

        val logText = TextView(this).apply {
            text = report
            setTextColor(Color.parseColor("#FCA5A5"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }

        logScroll.addView(logText)
        root.addView(title)
        root.addView(hint)
        root.addView(copyBtn)
        root.addView(retryBtn)
        root.addView(logScroll)
        setContentView(root)
    }

    companion object {
        const val EXTRA_CRASH_TEXT = "extra_crash_text"
    }
}
