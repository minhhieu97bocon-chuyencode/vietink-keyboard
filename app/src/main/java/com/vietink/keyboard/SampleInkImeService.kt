package com.vietink.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import com.vietink.keyboard.recognition.AssetVietnameseLanguageModel
import com.vietink.keyboard.recognition.InkConfig
import com.vietink.keyboard.recognition.InkStrokeData
import com.vietink.keyboard.recognition.ModelState
import com.vietink.keyboard.recognition.RecognitionListener
import com.vietink.keyboard.recognition.RecognitionOutput
import com.vietink.keyboard.recognition.SmartSpacing
import com.vietink.keyboard.recognition.VietnameseInkRecognizer

class SampleInkImeService : InputMethodService(), RecognitionListener {
    private lateinit var recognizer: VietnameseInkRecognizer
    private var inkView: InkView? = null
    private var composing = false
    private var secureField = false
    private var cursor = -1
    private var composingStart = -1
    /** Vị trí con trỏ do chính IME tạo ra, để phân biệt với người dùng chạm vào ô chữ. */
    private val expectedCursors = ArrayDeque<Int>()

    override fun onCreate() {
        super.onCreate()
        recognizer = VietnameseInkRecognizer(
            config = InkConfig(density = resources.displayMetrics.density),
            languageModel = AssetVietnameseLanguageModel(assets),
            onModelStateChanged = { state ->
                if (state is ModelState.Error) toast(state.message)
            },
            listener = this
        )
        recognizer.ensureModelReady()
    }

    override fun onCreateInputView(): View {
        val view = InkView(this)
        inkView = view
        val dp = resources.displayMetrics.density
        val bar = LinearLayout(this)
        fun key(label: String, action: () -> Unit) = bar.addView(
            Button(this).apply {
                text = label
                setOnClickListener { action() }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        key("Hoàn tác") {
            recognizer.undoLastStroke()
            view.invalidate()
        }
        key("Xóa nét") {
            recognizer.clear()
            view.invalidate()
        }
        key("⌫") { backspace() }
        key("Cách") {
            if (recognizer.hasPendingInk()) finishWord() else commitPiece(" ", smart = false)
        }
        key("Xong") { finishWord() }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (220 * dp).toInt()))
            addView(bar)
        }
    }

    private fun finishWord() {
        recognizer.recognizeNow()
    }

    override fun onInkCommitted(commitId: Long) {
        inkView?.invalidate()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // Ô nhập mới: không để commit cũ rơi sang đây.
        recognizer.clearAllPending()
        inkView?.invalidate()
        val type = attribute?.inputType ?: 0
        val variation = type and InputType.TYPE_MASK_VARIATION
        val kind = type and InputType.TYPE_MASK_CLASS
        secureField = (kind == InputType.TYPE_CLASS_TEXT &&
            (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) ||
            (kind == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        composing = false
        composingStart = -1
        cursor = attribute?.initialSelStart ?: -1
        expectedCursors.clear()
        syncContext()
    }

    override fun onFinishInput() {
        recognizer.clearAllPending()
        currentInputConnection?.finishComposingText()
        composing = false
        super.onFinishInput()
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val ownEdit = newSelStart == newSelEnd && expectedCursors.remove(newSelStart)
        cursor = newSelStart
        if (!ownEdit) {
            recognizer.clearAllPending()
            inkView?.invalidate()
            currentInputConnection?.finishComposingText()
            composing = false
            expectedCursors.clear()
        }
        syncContext()
    }

    /** preContext không bao gồm composing text (đó chính là từ đang được đoán). */
    private fun syncContext() {
        val ic = currentInputConnection
        // Không tách được composing text thì giữ context cũ, tránh preview lặp vô hạn.
        if (composing && composingStart < 0) return
        if (ic == null || secureField) {
            recognizer.updatePreContext("")
            return
        }
        var before = ic.getTextBeforeCursor(80, 0)?.toString().orEmpty()
        if (composing && composingStart >= 0 && cursor >= composingStart) {
            before = before.dropLast(minOf(cursor - composingStart, before.length))
        }
        recognizer.updatePreContext(before)
    }

    override fun onResult(output: RecognitionOutput) {
        if (output.isFinal) {
            commitPiece(output.bestText, smart = true)
            return
        }
        val ic = currentInputConnection ?: return
        if (secureField) return
        ic.beginBatchEdit()
        if (composing) ic.setComposingText("", 1)
        ic.finishComposingText()
        if (composing && composingStart >= 0) cursor = composingStart
        val edit = SmartSpacing.edit(ic.getTextBeforeCursor(80, 0)?.toString().orEmpty(), output.bestText)
        composingStart = cursor
        ic.setComposingText(edit.text, 1)
        composing = true
        moveCursorTo(cursor + edit.text.length)
        ic.endBatchEdit()
    }

    private fun commitPiece(word: String, smart: Boolean) {
        val ic = currentInputConnection ?: return
        ic.beginBatchEdit()
        if (composing) {
            ic.setComposingText("", 1)
            if (composingStart >= 0) cursor = composingStart
        }
        ic.finishComposingText()
        composing = false
        var text = word
        var deleted = 0
        if (smart) {
            val edit = SmartSpacing.edit(ic.getTextBeforeCursor(80, 0)?.toString().orEmpty(), word)
            text = edit.text
            deleted = edit.deleteBefore
            if (deleted > 0) ic.deleteSurroundingText(deleted, 0)
        }
        ic.commitText(text, 1)
        moveCursorTo(cursor - deleted + text.length)
        ic.endBatchEdit()
        syncContext()
    }

    private fun moveCursorTo(position: Int) {
        cursor = position
        expectedCursors.addLast(position)
        while (expectedCursors.size > 16) expectedCursors.removeFirst()
    }

    private fun backspace() {
        val ic = currentInputConnection ?: return
        if (recognizer.hasPendingInk() || composing) {
            recognizer.clear()
            inkView?.invalidate()
            return
        }
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
            moveCursorTo(cursor)
        } else {
            val before = ic.getTextBeforeCursor(2, 0)?.toString().orEmpty()
            val units = if (before.length == 2 && Character.isSurrogatePair(before[0], before[1])) 2 else 1
            if (before.isNotEmpty()) {
                ic.deleteSurroundingText(units, 0)
                moveCursorTo(cursor - units)
            }
        }
        syncContext()
    }

    override fun onPreviewCleared() {
        if (!composing) return
        currentInputConnection?.setComposingText("", 1)
        currentInputConnection?.finishComposingText()
        composing = false
        if (composingStart >= 0) moveCursorTo(composingStart)
    }

    override fun onError(message: String) = toast(message)

    override fun onCommitFailed(commitId: Long, message: String, strokes: List<InkStrokeData>) {
        onPreviewCleared()
        toast("$message (từ #$commitId)")
    }

    override fun onDestroy() {
        recognizer.close()
        super.onDestroy()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    /** Canvas tối giản: vẽ đúng buffer của recognizer nên khớp undo, cancel, palm và auto-commit. */
    private inner class InkView(context: Context) : View(context) {
        private val path = Path()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 3 * resources.displayMetrics.density
        }

        init {
            setBackgroundColor(Color.WHITE)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val handled = recognizer.onTouchEvent(event, width.toFloat(), height.toFloat())
            invalidate()
            return handled
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            path.rewind()
            for (stroke in recognizer.inkSnapshot()) {
                stroke.points.forEachIndexed { i, p ->
                    if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
                }
            }
            canvas.drawPath(path, paint)
        }
    }
}
