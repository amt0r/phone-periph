package com.phoneperiph.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Control messages transmitted as UTF-8 JSON objects on channel 0.
 * Unknown JSON properties and unknown message types ("t") are ignored for forward compatibility.
 */
sealed interface ControlMessage {
    data class Hello(
        val v: Int,
        val deviceId: String,
        val deviceName: String,
        val nonce: String,
        val caps: List<String> = emptyList(),
    ) : ControlMessage

    data class AuthProof(
        val proof: String,
    ) : ControlMessage

    data object AuthOk : ControlMessage

    data class AuthFail(
        val reason: String,
    ) : ControlMessage

    data class Ping(
        val id: Long,
    ) : ControlMessage

    data class Pong(
        val id: Long,
    ) : ControlMessage

    data class StartFeature(
        val feature: String,
        val params: JsonObject = JsonObject(emptyMap()),
    ) : ControlMessage

    data class StopFeature(
        val feature: String,
    ) : ControlMessage

    data class FeatureState(
        val feature: String,
        val state: String,
        val detail: String? = null,
    ) : ControlMessage

    data class Settings(
        val version: Long,
        val updatedBy: String,
        val doc: JsonObject,
    ) : ControlMessage

    data class Bye(
        val reason: String = "",
    ) : ControlMessage

    data class UdpOffer(
        val port: Int,
    ) : ControlMessage {
        init {
            if (port !in 1..65535) {
                throw ProtocolException("UdpOffer port out of range: $port")
            }
        }
    }

    /** Forward-compatibility placeholder for unrecognized control message types. */
    data class Unknown(
        val type: String,
    ) : ControlMessage
}

/**
 * JSON codec for [ControlMessage] (channel 0).
 */
object ControlJson {
    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Serializable
    private data class HelloDto(
        val v: Int,
        val deviceId: String,
        val deviceName: String,
        val nonce: String,
        val caps: List<String> = emptyList(),
    )

    @Serializable
    private data class AuthProofDto(val proof: String)

    @Serializable
    private data class AuthFailDto(val reason: String)

    @Serializable
    private data class PingDto(val id: Long)

    @Serializable
    private data class PongDto(val id: Long)

    @Serializable
    private data class StartFeatureDto(
        val feature: String,
        val params: JsonObject = JsonObject(emptyMap()),
    )

    @Serializable
    private data class StopFeatureDto(val feature: String)

    @Serializable
    private data class FeatureStateDto(
        val feature: String,
        val state: String,
        val detail: String? = null,
    )

    @Serializable
    private data class SettingsDto(
        val version: Long,
        val updatedBy: String,
        val doc: JsonObject,
    )

    @Serializable
    private data class ByeDto(val reason: String = "")

    @Serializable
    private data class UdpOfferDto(val port: Int)

    fun encode(message: ControlMessage): ByteArray =
        encodeToString(message).encodeToByteArray()

    fun encodeToString(message: ControlMessage): String {
        val obj: JsonObject = when (message) {
            is ControlMessage.Hello -> withType(
                "Hello",
                json.encodeToJsonElement(
                    HelloDto(message.v, message.deviceId, message.deviceName, message.nonce, message.caps)
                ).jsonObject,
            )
            is ControlMessage.AuthProof -> withType(
                "AuthProof",
                json.encodeToJsonElement(AuthProofDto(message.proof)).jsonObject,
            )
            ControlMessage.AuthOk -> buildJsonObject { put("t", "AuthOk") }
            is ControlMessage.AuthFail -> withType(
                "AuthFail",
                json.encodeToJsonElement(AuthFailDto(message.reason)).jsonObject,
            )
            is ControlMessage.Ping -> withType(
                "Ping",
                json.encodeToJsonElement(PingDto(message.id)).jsonObject,
            )
            is ControlMessage.Pong -> withType(
                "Pong",
                json.encodeToJsonElement(PongDto(message.id)).jsonObject,
            )
            is ControlMessage.StartFeature -> withType(
                "StartFeature",
                json.encodeToJsonElement(StartFeatureDto(message.feature, message.params)).jsonObject,
            )
            is ControlMessage.StopFeature -> withType(
                "StopFeature",
                json.encodeToJsonElement(StopFeatureDto(message.feature)).jsonObject,
            )
            is ControlMessage.FeatureState -> withType(
                "FeatureState",
                json.encodeToJsonElement(
                    FeatureStateDto(message.feature, message.state, message.detail)
                ).jsonObject,
            )
            is ControlMessage.Settings -> withType(
                "Settings",
                json.encodeToJsonElement(
                    SettingsDto(message.version, message.updatedBy, message.doc)
                ).jsonObject,
            )
            is ControlMessage.Bye -> withType(
                "Bye",
                json.encodeToJsonElement(ByeDto(message.reason)).jsonObject,
            )
            is ControlMessage.UdpOffer -> withType(
                "UdpOffer",
                json.encodeToJsonElement(UdpOfferDto(message.port)).jsonObject,
            )
            is ControlMessage.Unknown -> throw ProtocolException(
                "Cannot serialize unknown ControlMessage type '${message.type}'"
            )
        }
        return json.encodeToString(JsonObject.serializer(), obj)
    }

    fun decode(bytes: ByteArray): ControlMessage =
        decode(bytes.decodeToString())

    fun decode(jsonText: String): ControlMessage {
        val root = try {
            json.parseToJsonElement(jsonText)
        } catch (e: SerializationException) {
            throw ProtocolException("Malformed control JSON", e)
        } catch (e: IllegalArgumentException) {
            throw ProtocolException("Malformed control JSON", e)
        }

        if (root !is JsonObject) {
            throw ProtocolException("Control message must be a JSON object")
        }

        val typePrimitive = root["t"] as? JsonPrimitive
            ?: throw ProtocolException("Control message missing string discriminator 't'")
        if (!typePrimitive.isString || typePrimitive.content.isEmpty()) {
            throw ProtocolException("Control message discriminator 't' must be a non-empty string")
        }

        val type = typePrimitive.content
        return try {
            when (type) {
                "Hello" -> {
                    val dto = json.decodeFromJsonElement(HelloDto.serializer(), root)
                    ControlMessage.Hello(dto.v, dto.deviceId, dto.deviceName, dto.nonce, dto.caps)
                }
                "AuthProof" -> {
                    val dto = json.decodeFromJsonElement(AuthProofDto.serializer(), root)
                    ControlMessage.AuthProof(dto.proof)
                }
                "AuthOk" -> ControlMessage.AuthOk
                "AuthFail" -> {
                    val dto = json.decodeFromJsonElement(AuthFailDto.serializer(), root)
                    ControlMessage.AuthFail(dto.reason)
                }
                "Ping" -> {
                    val dto = json.decodeFromJsonElement(PingDto.serializer(), root)
                    ControlMessage.Ping(dto.id)
                }
                "Pong" -> {
                    val dto = json.decodeFromJsonElement(PongDto.serializer(), root)
                    ControlMessage.Pong(dto.id)
                }
                "StartFeature" -> {
                    val dto = json.decodeFromJsonElement(StartFeatureDto.serializer(), root)
                    ControlMessage.StartFeature(dto.feature, dto.params)
                }
                "StopFeature" -> {
                    val dto = json.decodeFromJsonElement(StopFeatureDto.serializer(), root)
                    ControlMessage.StopFeature(dto.feature)
                }
                "FeatureState" -> {
                    val dto = json.decodeFromJsonElement(FeatureStateDto.serializer(), root)
                    ControlMessage.FeatureState(dto.feature, dto.state, dto.detail)
                }
                "Settings" -> {
                    val dto = json.decodeFromJsonElement(SettingsDto.serializer(), root)
                    ControlMessage.Settings(dto.version, dto.updatedBy, dto.doc)
                }
                "Bye" -> {
                    val dto = json.decodeFromJsonElement(ByeDto.serializer(), root)
                    ControlMessage.Bye(dto.reason)
                }
                "UdpOffer" -> {
                    val dto = json.decodeFromJsonElement(UdpOfferDto.serializer(), root)
                    ControlMessage.UdpOffer(dto.port)
                }
                else -> ControlMessage.Unknown(type)
            }
        } catch (e: SerializationException) {
            throw ProtocolException("Invalid fields for control message '$type'", e)
        } catch (e: IllegalArgumentException) {
            throw ProtocolException("Invalid fields for control message '$type'", e)
        }
    }

    private fun withType(type: String, fields: JsonObject): JsonObject = buildJsonObject {
        put("t", type)
        for ((k, v) in fields) {
            if (k != "t") put(k, v)
        }
    }
}
