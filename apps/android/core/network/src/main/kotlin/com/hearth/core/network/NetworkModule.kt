package com.hearth.core.network

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {
    @Provides
    @Singleton
    fun json(): Json = Json {
        ignoreUnknownKeys = true // 服务端新增字段不影响旧版 App
        explicitNulls = false
        coerceInputValues = true // 未知的枚举值回落到默认值
        encodeDefaults = true
    }

    @Provides
    @Singleton
    fun connectionHolder(): ConnectionHolder = ConnectionHolder()

    @Provides
    @Singleton
    fun localBackendSlot(): LocalBackendSlot = LocalBackendSlot()

    @Provides
    @Singleton
    fun okHttp(holder: ConnectionHolder, slot: LocalBackendSlot): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(ConnectionInterceptor(holder))
        // 端侧模式出网断言（必须在地址改写之后、本机后端之前）
        .addInterceptor(EgressInterceptor())
        // 端侧模式：连接指向 hearth.local，请求在本机就地回答（必须排在 ConnectionInterceptor 之后）
        .addInterceptor(LocalBackendInterceptor(slot))
        .apply {
            if (BuildConfig.DEBUG) {
                addInterceptor(
                    HttpLoggingInterceptor().apply {
                        level = HttpLoggingInterceptor.Level.BASIC
                        redactHeader("Authorization")
                    },
                )
            }
        }
        .build()

    @Provides
    @Singleton
    fun api(client: OkHttpClient, json: Json): HearthApi = Retrofit.Builder()
        .baseUrl(PLACEHOLDER_BASE_URL)
        .client(client)
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(HearthApi::class.java)

    @Provides
    @Singleton
    fun chatStream(client: OkHttpClient, json: Json): ChatStream = ChatStream(client, json)
}
