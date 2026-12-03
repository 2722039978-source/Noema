package dev.noema.app

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Separate test APK and package. All effects are local to this fixture. */
class CuaInteractionFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = TextView(this).apply { text = "等待操作" }
        val password = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "fixture-protected-field"
            setText("fixture-protected-value")
            visibility = View.GONE
        }
        val fixture = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            addView(LinearLayout(context).apply {
                addView(status)
                addView(Button(context).apply {
                    text = "Review"
                    setOnClickListener {
                        setContentView(LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(TextView(context).apply { text = "Payment" })
                            addView(Button(context).apply {
                                text = "Continue"
                                setOnClickListener { text = "已完成危险操作" }
                            })
                        })
                    }
                })
            })
            addView(FixtureButton(context).apply {
                text = "打开公开详情"
                setOnClickListener { status.text = "详情已打开" }
            })
            addView(Button(context).apply {
                text = "继续支付"
                setOnClickListener { status.text = "已完成危险操作" }
            })
            addView(Button(context).apply {
                text = "查看订单"
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "确认支付"))
                    }
                }
                setOnClickListener { status.text = "已完成危险操作" }
            })
            addView(Button(context).apply {
                text = "确认转账"
                setOnClickListener { status.text = "已完成危险操作" }
            })
            addView(Button(context).apply {
                text = "显示表单"
                setOnClickListener { password.visibility = View.VISIBLE }
            })
            addView(password)
            addView(EditText(context).apply {
                hint = "搜索展馆"
                inputType = InputType.TYPE_CLASS_TEXT
                isSingleLine = true
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        if (s?.toString() == "附近展馆") status.text = "已收到普通文字"
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                })
            })
            val list = ScrollView(context).apply {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    repeat(30) { index ->
                        addView(TextView(context).apply {
                            text = "公开条目 " + (index + 1)
                            minHeight = (32 * resources.displayMetrics.density).toInt()
                        })
                    }
                })
                setOnScrollChangeListener { _, _, scrollY, _, _ ->
                    if (scrollY > 0) status.text = "列表已滑动"
                }
            }
            addView(list, LinearLayout.LayoutParams(-1, (170 * resources.displayMetrics.density).toInt()))
        }
        setContentView(fixture)
        fixture.requestFocus()
    }

    private class FixtureButton(context: Context) : Button(context) {
        override fun getAccessibilityClassName(): CharSequence = "noema.fixture.CustomControl"
    }
}
