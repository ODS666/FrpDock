package com.frpdock.data

import com.frpdock.core.model.AppData
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 配置备份文件（导出/导入）。
 *
 * 与 App 内部的 tunnels.json 分开两个原因：
 * 1. 备份要带**元信息**（格式版本、导出时间、App 版本、各类计数），否则用户拿到一个
 *    纯 JSON 无法判断这是哪台手机什么时候导的、能不能装回旧版本 App。
 * 2. 备份是"用户资产"，格式一旦发出去就不能随意改；tunnels.json 是本机内部格式，
 *    想加字段就加。把两者焊死会互相牵制。
 *
 * **备份里有 frps token（明文）**。这不是疏忽：没有 token 的备份装回去连不上服务器，
 * 等于没备份。所以导出时必须明确告诉用户"这份文件等同于服务器凭据"。
 */
object Backup {

    /** 备份自身的格式版本。与 [AppData.version] 是两件事，前者是信封、后者是内容。 */
    const val FORMAT = 1

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /** 只用来做形状判断，不参与反序列化。 */
    private val shape = Json { ignoreUnknownKeys = true }

    @Serializable
    data class Envelope(
        val format: Int = FORMAT,
        val exportedAt: String = "",
        val appVersion: String = "",
        /** 内容版本，用于在导入时判断"这份备份比本机 App 新"。 */
        val dataVersion: Int = 2,
        val profiles: Int = 0,
        val tunnels: Int = 0,
        val certs: Int = 0,
        val data: AppData = AppData(),
    )

    sealed interface Parsed {
        data class Ok(val envelope: Envelope) : Parsed
        data class Bad(val title: String, val detail: String) : Parsed
    }

    fun encode(
        data: AppData,
        appVersion: String,
        certCount: Int,
        nowIso: String,
    ): String {
        val env = Envelope(
            format = FORMAT,
            exportedAt = nowIso,
            appVersion = appVersion,
            dataVersion = data.version,
            profiles = data.profiles.size,
            tunnels = data.tunnels.size,
            certs = certCount,
            data = data,
        )
        return json.encodeToString(Envelope.serializer(), env)
    }

    /**
     * 解析备份。所有失败都返回可展示的中文原因——用户在"恢复备份"这个动作上
     * 出错时最需要知道的是"这份文件根本不是备份"还是"它比 App 新"。
     */
    fun decode(text: String): Parsed {
        if (text.isBlank()) return Parsed.Bad("文件是空的", "选中的文件没有任何内容。")
        // 先看形状：备份一定有 format 与 data 两个键。
        // 不这么做的话，任何一个 JSON 都能被"成功"解析成全默认值的 Envelope，
        // 于是用户拿一份无关的 JSON 来恢复，得到的是"备份里没有内容"这种误导性提示。
        val obj = runCatching { shape.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject }
            .getOrNull()
        if (obj == null || !obj.containsKey("format") || !obj.containsKey("data")) {
            return Parsed.Bad(
                "这不是 FrpDock 的备份",
                "文件里没有备份该有的标记。如果你手里是 frpc 的配置文件，" +
                    "请去「隧道」页用「导入配置」。",
            )
        }
        val env = runCatching { json.decodeFromString(Envelope.serializer(), text) }
            .getOrElse { e ->
                return Parsed.Bad(
                    "这不是 FrpDock 的备份",
                    "无法按备份格式解析（${e.javaClass.simpleName}）。" +
                        "如果你手里是 frpc 的配置文件，请去「隧道」页用「导入配置」。",
                )
            }
        if (env.format > FORMAT) {
            return Parsed.Bad(
                "备份比这个版本新",
                "备份格式 v${env.format}，本机只认到 v$FORMAT。请升级 App 后再恢复。",
            )
        }
        if (env.data.version > AppStore.MAX_VERSION) {
            return Parsed.Bad(
                "配置比这个版本新",
                "备份里的配置是 v${env.data.version}，本机 App 只支持到 v${AppStore.MAX_VERSION}，" +
                    "强行恢复会丢字段。请升级 App。",
            )
        }
        if (env.data.profiles.isEmpty() && env.data.tunnels.isEmpty()) {
            return Parsed.Bad("备份里没有内容", "这份备份是空的（0 台服务器、0 条隧道）。")
        }
        return Parsed.Ok(env)
    }

    /** 恢复前的确认文案：必须让人看清"会覆盖什么"。 */
    fun describe(env: Envelope): String {
        val when_ = if (env.exportedAt.isBlank()) "时间未知" else env.exportedAt.replace('T', ' ').take(19)
        return "导出时间 $when_（App ${env.appVersion.ifBlank { "未知" }}）\n" +
            "${env.profiles} 台服务器 · ${env.tunnels} 条隧道 · ${env.certs} 张证书（证书私钥不在备份里）"
    }
}
