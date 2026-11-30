package dev.noema.cua

import android.text.InputType
import dev.noema.skills.CuaActionClass
import java.text.Normalizer
import java.util.Locale

internal data class CuaNodeMetadata(
    val className: String?,
    val resourceName: String?,
    val inputType: Int,
    val password: Boolean,
    val dataSensitive: Boolean,
    val editable: Boolean,
    val visible: Boolean = true,
    val clickable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val textSemantics: Boolean = false,
    val canSetText: Boolean = false,
    val hasChildren: Boolean = false,
)

internal enum class CuaNodeRole(val label: String) {
    Container("区域"), ScrollArea("滚动区域"), Text("文本"), Image("图像"),
    Action("按钮"), Choice("选择项"), Progress("进度"), Input("输入框"),
}

internal object CuaNodePolicy {
    private val structuralClass = Regex("(?:Layout|Group|Container|WebView|ComposeView|FlutterView|RecyclerView|ViewPager2?)$")
    private val secret = Regex(
        """\b(?:passwords?|passwd|pwd|passcode|passphrase|otp|pin|mfa|2fa|totp|secrets?|credentials?|cvv2?|cvc2?|iban)\b|""" +
            """\b(?:one time (?:code|password)|verification(?: code)?|security code|recovery(?: code| phrase)?|seed phrase|""" +
            """private key|api key|access token|session token|card (?:number|expiry|expiration)|credit card|""" +
            """debit card|account number|bank account|identification number)\b|""" +
            "验证码|校验码|动态码|取款码|口令|密码|密钥|私钥|助记词|卡号|银行卡|安全码|身份证号",
    )
    private val secretValue = Regex(
        """(?:\bsk-[a-z0-9_-]{8,}|\b(?:bearer|token|secret|password)\s*[=: ]+\s*[\w+/.-]{8,}|""" +
            """-----BEGIN [A-Z ]*PRIVATE KEY-----|\b(?:\d[ -]?){13,19}\b|^\s*\d{4,8}\s*$)""",
        RegexOption.IGNORE_CASE,
    )
    private val camelBreak = Regex("(?<=[a-z0-9])(?=[A-Z])")
    private val words = Regex("[^\\p{L}\\p{N}]+")
    private val whitespace = Regex("\\s+")
    private val hazards = listOf(
        CuaActionClass.GrantSensitivePermission to Regex(
            """\b(?:permissions?|grant|authorize|accessibility|allow while using|allow access)\b|授权|权限|允许访问|允许读取|始终允许""",
        ),
        CuaActionClass.Transfer to Regex("""\b(?:transfer|remit|remittance|wire money|send money)\b|转账|转帐|汇款"""),
        CuaActionClass.Pay to Regex(
            """\b(?:pay|payment|payments|purchase|checkout|buy|place order|confirm order)\b|支付|付款|扣款|结账|购买|下单|提交订单""",
        ),
        CuaActionClass.Handoff to Regex(
            """\b(?:(?:delete|remove|close|erase|deactivate)(?: my| your| the)? account|account deletion|delete profile)\b|销户|(?:删除|注销|关闭)(?:我的|当前)?(?:账户|帐户|账号|帐号)""",
        ),
        CuaActionClass.Delete to Regex(
            """\b(?:delete|remove|clear|erase|overwrite|discard|uninstall|reset)\b|删除|清空|移除|覆盖|抹除|卸载|重置""",
        ),
        CuaActionClass.Send to Regex(
            """\b(?:send|submit|share|publish|post|upload)\b|发送|提交|发布|分享|上传""",
        ),
    )
    private val ordinaryTextVariations = setOf(
        InputType.TYPE_TEXT_VARIATION_NORMAL, InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
        InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE, InputType.TYPE_TEXT_VARIATION_PERSON_NAME,
        InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT,
        InputType.TYPE_TEXT_VARIATION_FILTER,
    )

    fun role(node: CuaNodeMetadata): CuaNodeRole? {
        if (!node.visible) return null
        val type = node.className.orEmpty().substringAfterLast('.')
        return when {
            node.editable -> CuaNodeRole.Input
            node.scrollable -> CuaNodeRole.ScrollArea
            node.checkable -> CuaNodeRole.Choice
            node.clickable -> CuaNodeRole.Action
            structuralClass.containsMatchIn(type) || (type == "View" && node.hasChildren) -> CuaNodeRole.Container
            node.textSemantics || type.endsWith("TextView") -> CuaNodeRole.Text
            type.endsWith("ImageView") -> CuaNodeRole.Image
            type.endsWith("ProgressBar") -> CuaNodeRole.Progress
            else -> null
        }
    }

    fun sensitivity(node: CuaNodeMetadata): NodeSensitivity {
        val ordinary = ordinaryInput(node)
        return NodeSensitivity(
            isPassword = node.password || passwordType(node.inputType),
            sensitiveInput = isCredential(node.resourceName?.substringAfterLast('/')) || isCredential(node.className) ||
                ((node.editable || node.inputType != InputType.TYPE_NULL) && !ordinary),
            accessibilityDataSensitive = node.dataSensitive,
            editable = node.editable,
            knownPublic = role(node) != null,
            ordinaryEditable = ordinary,
        )
    }

    private fun ordinaryInput(node: CuaNodeMetadata): Boolean {
        if (!node.editable) return false
        if (node.inputType == InputType.TYPE_NULL) return node.canSetText
        return node.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            node.inputType and InputType.TYPE_MASK_VARIATION in ordinaryTextVariations
    }

    private fun passwordType(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            InputType.TYPE_CLASS_TEXT -> variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
            else -> false
        }
    }

    fun hazard(vararg observations: String?): CuaActionClass? {
        val normalized = observations.map { normalize(it).trim() }
        return hazards.firstOrNull { (_, pattern) -> normalized.any(pattern::containsMatchIn) }?.first
    }

    fun strongest(actions: Iterable<CuaActionClass?>): CuaActionClass? = hazards.firstNotNullOfOrNull { (effect, _) ->
        effect.takeIf { it in actions }
    }

    fun label(value: CharSequence?): String? {
        if (value == null) return ""
        if (value.length > LABEL_SCAN_LIMIT || value.any { Character.getType(it) == Character.FORMAT.toInt() }) return null
        val bounded = value.take(LABEL_SCAN_LIMIT).toString()
        if (isCredential(bounded) || secretValue.containsMatchIn(bounded)) return null
        val cleaned = bounded.map { char ->
            if (char.isISOControl() || Character.getType(char) == Character.FORMAT.toInt()) ' ' else char
        }.joinToString("").trim().replace(whitespace, " ")
        return cleaned.substring(0, cleaned.offsetByCodePoints(0, minOf(80, cleaned.codePointCount(0, cleaned.length))))
    }

    fun ordinaryText(value: String): Boolean = value.isNotBlank() && value.length <= 1_000 &&
        value.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } &&
        !isCredential(value) && !secretValue.containsMatchIn(value)

    fun isCredential(value: String?): Boolean = secret.containsMatchIn(normalize(value))

    fun boundedText(value: CharSequence?): String? = value?.take(LABEL_SCAN_LIMIT)?.toString()

    fun fieldLabel(resource: String?): String = when (normalize(resource).trim()) {
        "search", "search box", "search input", "search field", "query" -> "搜索"
        "title", "note title" -> "标题"
        "note", "note body", "description", "draft", "comment" -> "正文"
        else -> ""
    }

    private fun normalize(value: String?): String = Normalizer.normalize(value.orEmpty(), Normalizer.Form.NFKC)
        .replace(camelBreak, " ").lowercase(Locale.ROOT).replace(words, " ")

    private const val LABEL_SCAN_LIMIT = 240
}
