package cn.evolvefield.onebot.client.util

import com.google.gson.JsonObject

class ActionFailedException(
    val action: String,
    val app: String,
    val msg: String,
    val json: JsonObject
): OnebotException("[$action] 请求失败 (app=$app, echo=${json["echo"]}, retcode=${json["retcode"]}) $msg")

open class OnebotException(
    val info: String
): IllegalStateException(info)
