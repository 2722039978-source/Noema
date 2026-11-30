package dev.noema.office

import dev.noema.skills.ArtifactWriter
import dev.noema.skills.CardEnvelope
import dev.noema.skills.ModelResult
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillTool
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.Verification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.UUID

class OfficeGenerateSkill(private val artifacts: ArtifactWriter) : SkillTool<OfficeArguments> {
    override val key = Key
    override val arguments = OfficeArguments.serializer()

    override suspend fun execute(arguments: OfficeArguments, context: ToolExecutionContext<*>): SkillResult = officeQueue.withLock {
        if (context.scope is SessionScope.Ephemeral) return@withLock SkillResult.Failure(
            SkillFailureCode.Denied, "临时对话不可调用 Office 交付", ToolEffectState.NotDispatched,
        )
        if (context.key != Key) return@withLock SkillResult.Failure(
            SkillFailureCode.Denied, "Office 技能修订不匹配", ToolEffectState.NotDispatched,
        )
        val format = arguments.format
        val name = arguments.name.takeIf { it.endsWith(".${format.extension}", ignoreCase = true) }
            ?: "${arguments.name}.${format.extension}"
        val bytes = try {
            withContext(Dispatchers.IO) { OfficeEngine.generate(arguments) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            return@withLock SkillResult.Failure(SkillFailureCode.InvalidArguments, "Office 文稿参数不可用", ToolEffectState.NotDispatched)
        } catch (_: LinkageError) {
            return@withLock failure("当前 Office 运行组件加载失败")
        } catch (_: Exception) {
            return@withLock failure("Office 文稿生成或结构核验失败")
        }

        val digest = withContext(Dispatchers.Default) { sha256(bytes) }
        val delivered = try {
            artifacts.write(context, name, format.mime, format.previewKind, bytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withLock failure("Office 草稿写后回读失败")
        }
        if (delivered.verification != Verification.Verified || delivered.sha256 != digest ||
            delivered.byteCount != bytes.size.toLong() || delivered.mime != format.mime || delivered.previewKind != format.previewKind) {
            return@withLock failure("Office 草稿与回读结果不一致")
        }

        val turn = context.scope.turn
        val card = CardEnvelope(1, 0, delivered.kind, UUID.randomUUID().toString(), 0,
            turn.turnId, turn.runId, context.callId, key.skillId, delivered)
        SkillResult.Success(
            ModelResult("${format.extension.uppercase()} 已重新打开核验，包含 ${arguments.pages.size} 个部分。", emptyList()),
            listOf(card), delivered.artifactId,
        )
    }

    private fun failure(message: String) = SkillResult.Failure(
        SkillFailureCode.VerificationFailed, message, ToolEffectState.NotDispatched,
    )

    companion object {
        val Key = SkillKey("office.generate", "2", sha256("office.generate/v2/Pptx+Docx+Xlsx/name/theme/pages:title,rows,layout,subtitle".encodeToByteArray()))
        private val officeQueue = Mutex()

        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
    }
}
