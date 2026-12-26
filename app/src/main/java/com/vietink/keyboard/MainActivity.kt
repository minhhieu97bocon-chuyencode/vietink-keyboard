package com.vietink.keyboard

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F7F8FA"))
            setPadding(px(20), px(28), px(20), px(24))
        }

        val title = TextView(this).apply {
            text = "VietInk Keyboard"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
        }

        val subtitle = TextView(this).apply {
            text = "Bàn phím vẽ chữ tiếng Việt offline (ML Kit Digital Ink)."
            textSize = 14f
            setTextColor(Color.parseColor("#4B5563"))
            setPadding(0, px(6), 0, px(20))
        }

        val enableBtn = makeButton("1. Bật bàn phím VietInk trong Cài đặt", "#2563EB", px(12)) {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }

        val pickBtn = makeButton("2. Chọn VietInk làm bàn phím mặc định", "#0F766E", px(12)) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        }

        val testLabel = TextView(this).apply {
            text = "3. Ô thử viết tay ngay tại đây:"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1F2937"))
            setPadding(0, px(20), 0, px(8))
        }

        val testInput = EditText(this).apply {
            hint = "Chạm vào đây để bật bàn phím và viết thử..."
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(px(14), px(12), px(14), px(12))
            setTextColor(Color.parseColor("#111827"))
            setHintTextColor(Color.parseColor("#9CA3AF"))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = px(12).toFloat()
                setStroke(px(1), Color.parseColor("#D1D5DB"))
            }
        }

        val note = TextView(this).apply {
            text = "Lưu ý: Lần đầu mở bàn phím cần có mạng để tải model tiếng Việt (~20MB), sau đó nhận diện hoàn toàn offline."
            textSize = 12f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(0, px(14), 0, 0)
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(enableBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(48)).apply {
            bottomMargin = px(12)
        })
        root.addView(pickBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(48)))
        root.addView(testLabel)
        root.addView(testInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(note)

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        })
    }

    private fun makeButton(label: String, hexColor: String, radiusPx: Int, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = radiusPx.toFloat()
            }
            setOnClickListener { onClick() }
        }
    }
}
