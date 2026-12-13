package providers

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.registry.ModelRegistry
import yao.UserWarnings

/**
 * 模型能力补齐：四协议请求构建都以 abilities 含 TOOL 为发送工具定义的前提，
 * abilities 为空时工具会静默不发给模型。配置里为空的模型在运行时按
 * 模型名能力匹配补齐；匹配不到的文本模型默认开工具与推理。
 * 只补运行时对象，不改写用户配置文件；补齐发生时显式提示一次。
 */
fun Model.withFilledAbilities(): Model {
    if (abilities.isNotEmpty() || type != ModelType.CHAT) return this
    val matched = ModelRegistry.MODEL_ABILITIES.getData(modelId)
    val filled = matched.ifEmpty { listOf(ModelAbility.TOOL, ModelAbility.REASONING) }
    UserWarnings.postOnce(
        "model-abilities-filled-$modelId",
        "模型 $modelId 未配置能力，已按名称匹配补齐为 ${filled.joinToString()}（仅运行时生效，未改配置文件）。",
    )
    return copy(abilities = filled)
}

/** 默认/种子模型：文本模型默认开工具与推理。 */
fun defaultChatModel(modelId: String): Model = Model(
    modelId = modelId,
    displayName = modelId,
    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
)
