package dev.noema.cua

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Test APK only. Tap the public color tile to switch variants before a fresh system projection consent. */
class ProjectionFixtureActivity : Activity() {
    @Suppress("DEPRECATION") // API 26–29 use the legacy immersive flags.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        val layout = FrameLayout(this).apply {
            isFocusableInTouchMode = true
            addView(PatternView(context), FrameLayout.LayoutParams(-1, -1))
            if (intent.getBooleanExtra(ShowIncompleteSafeBranch, false)) {
                addView(UnavailableChildContainer(context), FrameLayout.LayoutParams(140, 90, Gravity.CENTER))
                addView(TextView(context).apply { text = "公开文字区域" },
                    FrameLayout.LayoutParams(160, 55, Gravity.TOP or Gravity.START))
            } else addView(EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText("fixture-test-secret")
                contentDescription = "投屏验收密码控件"
            }, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                bottomMargin = (96 * resources.displayMetrics.density).toInt()
            })
            if (intent.getBooleanExtra(ShowAccessibilityContainers, false)) {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    listOf("androidx.recyclerview.widget.RecyclerView", "androidx.core.widget.NestedScrollView",
                        "androidx.viewpager2.widget.ViewPager2").forEach { role ->
                        addView(ReportedContainer(context, role).apply {
                            addView(TextView(context).apply { text = "夹具子节点" })
                        })
                    }
                    addView(OpaqueControl(context).apply {
                        contentDescription = "opaque outer marker"
                        addView(TextView(context).apply { text = "opaque nested marker" })
                    })
                    addView(LinearLayout(context).apply {
                        contentDescription = "ancestor private sample"
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                        addView(EditText(context).apply {
                            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                            setText("child private sample")
                        })
                    })
                    addView(EditText(context).apply {
                        hint = "搜索样本"
                        inputType = InputType.TYPE_CLASS_TEXT
                        setText("existing value stays private")
                        contentDescription = "editable private mirror"
                    })
                    if (Build.VERSION.SDK_INT >= 34) {
                        addView(LinearLayout(context).apply {
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                            setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                            addView(TextView(context).apply { text = "platform marked private value" })
                        })
                    }
                }, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
            }
        }
        setContentView(layout)
        layout.requestFocus()
    }

    private class OpaqueControl(context: Context) : LinearLayout(context) {
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }
        override fun getAccessibilityClassName(): CharSequence = "noema.fixture.OpaqueControl"
    }

    private class UnavailableChildContainer(context: Context) : FrameLayout(context) {
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

        private val provider = object : AccessibilityNodeProvider() {
            @Suppress("DEPRECATION")
            override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
                if (virtualViewId != View.NO_ID) return null
                return AccessibilityNodeInfo.obtain(this@UnavailableChildContainer).apply {
                    this@UnavailableChildContainer.onInitializeAccessibilityNodeInfo(this)
                    className = "android.widget.FrameLayout"
                    addChild(this@UnavailableChildContainer, 750)
                }
            }
        }

        override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider = provider
    }

    /** Framework nodes for exact reported class names without adding production widget dependencies. */
    private class ReportedContainer(context: Context, private val reportedClass: String) : LinearLayout(context) {
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

        override fun getAccessibilityClassName(): CharSequence = reportedClass

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isScrollable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        }
    }

    private class PatternView(context: Context) : View(context) {
        private val paint = Paint()
        private var variant = 0

        init {
            contentDescription = "切换公开对照色块"
            setOnClickListener {
                variant = 1 - variant
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(0xFFF7FAFE.toInt())
            for (tile in ProjectionFixtureTemplate.paintAreas(variant)) {
                paint.color = tile.color
                canvas.drawRect(
                    (tile.left - 4) * width / 1000f, (tile.top - 4) * height / 1000f,
                    (tile.right + 4) * width / 1000f, (tile.bottom + 4) * height / 1000f, paint,
                )
            }
        }
    }

    internal companion object {
        const val ShowAccessibilityContainers = "show_accessibility_containers"
        const val ShowIncompleteSafeBranch = "show_incomplete_safe_branch"
    }
}
