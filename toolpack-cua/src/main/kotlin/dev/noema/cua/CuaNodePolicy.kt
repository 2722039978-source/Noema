package dev.noema.cua

import android.text.InputType
import dev.noema.skills.CuaActionClass
import java.util.Locale

internal data class CuaNodeMetadata(
    val className: String?,
    val resourceName: String?,
    val inputType: Int,
    val password: Boolean,
    val dataSensitive: Boolean,
    val editable: Boolean,
)

internal enum class CuaNodeRole(val label: String) {
    Container("区域"), ScrollArea("滚动区域"), Text("文本"), Image("图像"),
    Action("按钮"), Choice("选择项"), Progress("进度"),
}

internal object CuaNodePolicy {
    private val roles = mapOf(
        "android.view.ViewGroup" to CuaNodeRole.Container,
        "android.widget.FrameLayout" to CuaNodeRole.Container,
        "android.widget.LinearLayout" to CuaNodeRole.Container,
        "android.widget.RelativeLayout" to CuaNodeRole.Container,
        "android.widget.TableLayout" to CuaNodeRole.Container,
        "android.widget.TableRow" to CuaNodeRole.Container,
        "androidx.recyclerview.widget.RecyclerView" to CuaNodeRole.Container,
        "androidx.core.widget.NestedScrollView" to CuaNodeRole.Container,
        "android.widget.ScrollView" to CuaNodeRole.ScrollArea,
        "android.widget.HorizontalScrollView" to CuaNodeRole.ScrollArea,
        "android.widget.ListView" to CuaNodeRole.ScrollArea,
        "android.widget.GridView" to CuaNodeRole.ScrollArea,
        "android.widget.TextView" to CuaNodeRole.Text,
        "android.widget.ImageView" to CuaNodeRole.Image,
        "android.widget.Button" to CuaNodeRole.Action,
        "android.widget.ImageButton" to CuaNodeRole.Action,
        "android.widget.CompoundButton" to CuaNodeRole.Choice,
        "android.widget.Switch" to CuaNodeRole.Choice,
        "android.widget.CheckBox" to CuaNodeRole.Choice,
        "android.widget.RadioButton" to CuaNodeRole.Choice,
        "android.widget.ProgressBar" to CuaNodeRole.Progress,
    )
    private val sensitive = Regex("(?:password|passwd|pwd|passcode|otp|pin(?:$|_)|verification|security_code|" +
        "recovery|seed_phrase|private_key|credential|card_number|credit_card|cvv|cvc|iban|account_number|验证码|密码|密钥)")
    private val camelBreak = Regex("(?<=[a-z0-9])(?=[A-Z])")

    fun role(className: String?): CuaNodeRole? = roles[className]

    fun sensitivity(node: CuaNodeMetadata): NodeSensitivity = NodeSensitivity(
        isPassword = node.password,
        sensitiveInput = node.inputType != InputType.TYPE_NULL || sensitive.containsMatchIn(id(node.resourceName)),
        accessibilityDataSensitive = node.dataSensitive,
        editable = node.editable,
        knownPublic = role(node.className) != null,
    )

    fun hazard(resourceName: String?): CuaActionClass? {
        val tokens = id(resourceName).split('_').toSet()
        return when {
            tokens.any { it in setOf("permission", "permissions", "grant", "authorize", "accessibility") } ->
                CuaActionClass.GrantSensitivePermission
            tokens.any { it in setOf("transfer", "remit", "remittance", "转账") } -> CuaActionClass.Transfer
            tokens.any { it in setOf("pay", "payment", "purchase", "checkout", "buy", "支付") } -> CuaActionClass.Pay
            tokens.any { it in setOf("delete", "remove", "clear", "erase", "overwrite", "删除") } -> CuaActionClass.Delete
            tokens.any { it in setOf("send", "submit", "share", "publish", "post", "发送") } -> CuaActionClass.Send
            else -> null
        }
    }

    private fun id(resourceName: String?): String = resourceName.orEmpty().substringAfterLast('/')
        .replace(camelBreak, "_").lowercase(Locale.ROOT).replace('-', '_')
}

/** All access is under the same lock as final system dispatch and stop. */
internal class CuaApprovalLedger {
    private var pending: CuaApprovalClaim? = null
    private var expires = 0L
    private var authorized = false

    fun issue(claim: CuaApprovalClaim, now: Long) {
        pending = claim
        expires = now + CUA_APPROVAL_MILLIS
        authorized = false
    }

    fun authorize(id: String, now: Long): Boolean {
        if (pending?.id != id || now >= expires || authorized) return false
        authorized = true
        return true
    }

    fun consume(claim: CuaApprovalClaim, now: Long): Boolean {
        if (!authorized || now >= expires || pending != claim) return false
        clear()
        return true
    }

    fun clear() {
        pending = null
        expires = 0
        authorized = false
    }
}

internal const val CUA_APPROVAL_MILLIS = 30_000L
