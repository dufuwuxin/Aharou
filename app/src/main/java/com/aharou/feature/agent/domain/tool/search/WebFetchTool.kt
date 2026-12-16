package com.aharou.feature.agent.domain.tool.search

import com.aharou.core.content.ContentParser
import com.aharou.core.content.ContentProcessClient
import com.aharou.core.net.UrlSafetyPolicy
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import java.net.URI
import javax.inject.Inject
import kotlin.coroutines.coroutineContext

class WebFetchTool @Inject constructor(private val contentParser: ContentProcessClient) : AgentTool() {

    private companion object {
        const val TAG = "WebFetchTool"
        // 较新的桌面 Chrome 版本，搭配下方 sec-ch-ua / sec-fetch-* 请求头以贴近真实浏览器指纹
        const val USER_AGENT = (
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 " +
            "Safari/537.36"
        )

        /** 手动跟随重定向的上限：每跳都要重做主机校验，防止用跳转绕过内网拦截。 */
        const val MAX_REDIRECTS = 5
        // 保留既有 XML MIME 判别，显式选择隔离解析器。
        val XML_CONTENT_TYPE = Regex("""\w+/\w*\+?xml.*""")

        /** [URI] 解析不出 host 时的兜底提取（含端口/方括号）。 */
        val HOST_FALLBACK = Regex("^https?://([^/?#]+)", RegexOption.IGNORE_CASE)
    }

    override val name = "webfetch"
    override val description = "抓取指定 HTTP/HTTPS 网页内容。支持提取网页正文为纯文本或返回原始 HTML 结构。"
    override val capabilities = setOf(ToolCapability.NETWORK_READ)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "url" to ToolParameter(
            name = "url",
            type = ParameterType.STRING,
            description = "需要抓取的网页完整 URL (必须以 http:// 或 https:// 开头)",
            required = true
        ),
        "format" to ToolParameter(
            name = "format",
            type = ParameterType.STRING,
            description = "返回格式：text（默认，去除广告/脚本/样式，仅保留正文）或 html（原始 HTML 源码）",
            enum = listOf("text", "html"),
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val url = args["url"]?.jsonPrimitive?.contentOrNull ?: return ToolResult.Error("缺少 url 参数")
        val format = args["format"]?.jsonPrimitive?.contentOrNull ?: "text"

        return if (!url.startsWith("http://") && !url.startsWith("https://")) {
            ToolResult.Error("URL 必须以 http:// 或 https:// 开头")
        } else withContext(Dispatchers.IO) {
            blockedReason(url)?.let { return@withContext ToolResult.Error(it) }
            try {
                FileLogger.i(TAG, "正在抓取网页: $url, format=$format")

                // 从顶层捕获非 HTTP 的连接异常（DNS、超时、SSL 等），直接把具体原因回传给 AI，不做兜底猜测
                val response = try {
                    fetchResponse(url)
                } catch (e: FetchException) {
                    return@withContext ToolResult.Error(e.detailedMessage(url))
                }

                coroutineContext.ensureActive()
                val finalOutput = contentParser.parse(
                    response.bytes, response.charset, response.baseUri, format == "html", response.xml
                )

                ToolResult.Success(kotlinx.serialization.json.JsonPrimitive(finalOutput))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.e(TAG, "抓取网页时发生异常", e)
                ToolResult.Error("抓取失败: ${e.message}")
            }
        }
    }

    /**
     * 目标主机命中禁用网段时返回给模型的拒绝文案；允许（或无法判定）返回 null。
     * 判定前先解析出主机名——[URI] 对含特殊字符的 URL 会抛异常，此时退回正则提取。
     */
    private fun blockedReason(url: String): String? {
        val host = runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: HOST_FALLBACK.find(url)?.groupValues?.get(1)?.let { raw ->
                if (raw.startsWith("[")) raw.substringAfter("[").substringBefore("]")
                else raw.substringBefore(":")
            }
            ?: return null
        return if (UrlSafetyPolicy.isBlockedHost(host)) {
            "拒绝访问本机或内网地址：$host"
        } else {
            null
        }
    }

    private data class FetchResponse(val bytes: ByteArray, val charset: String?, val baseUri: String, val xml: Boolean)

    private suspend fun fetchResponse(url: String): FetchResponse {
        var current = url
        var redirects = 0
        while (true) {
            coroutineContext.ensureActive()
            val response = try {
                Jsoup.connect(current)
                    .userAgent(USER_AGENT)
                    .header(
                        "Accept",
                        "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
                    )
                    .header("Accept-Language", "en-US,en;q=0.9")
                    // 真桌面 Chrome 一定会发送的 sec-ch-ua 系列客户端提示
                    .header(
                        "Sec-Ch-Ua",
                        "\"Chromium\";v=\"132\", \"Not A(Brand\";v=\"99\", \"Google Chrome\";v=\"132\""
                    )
                    .header("Sec-Ch-Ua-Mobile", "?0")
                    .header("Sec-Ch-Ua-Platform", "\"Windows\"")
                    // Fetch Metadata 请求头，现代浏览器发页面请求时必带
                    .header("Sec-Fetch-Dest", "document")
                    .header("Sec-Fetch-Mode", "navigate")
                    .header("Sec-Fetch-Site", "none")
                    .header("Sec-Fetch-User", "?1")
                    .header("Upgrade-Insecure-Requests", "1")
                    // 关掉自动跟随：跳转目标要在下一圈重新过主机校验，否则能被 302 到内网绕过拦截
                    .followRedirects(false)
                    .ignoreHttpErrors(true)
                    .maxBodySize(ContentParser.MAX_INPUT_BYTES)
                    .timeout(15000) // 15秒超时
                    .ignoreContentType(true)
                    .execute()
            } catch (e: org.jsoup.UnsupportedMimeTypeException) {
                FileLogger.e(TAG, "不支持的响应类型: ${e.getMimeType()} - ${e.getUrl()}", e)
                throw FetchException("不支持的响应 MIME 类型: ${e.getMimeType()}")
            } catch (e: java.net.SocketTimeoutException) {
                FileLogger.e(TAG, "请求超时: $current", e)
                throw FetchException("请求超时（15 秒内未响应）")
            } catch (e: java.net.UnknownHostException) {
                FileLogger.e(TAG, "DNS 解析失败: $current", e)
                throw FetchException("无法解析主机名：$current")
            } catch (e: javax.net.ssl.SSLException) {
                FileLogger.e(TAG, "SSL 握手失败: $current", e)
                throw FetchException("SSL/TLS 握手失败：${e.message ?: "未知原因"}")
            } catch (e: java.io.IOException) {
                FileLogger.e(TAG, "网络 I/O 异常: ${e.message} - $current", e)
                throw FetchException("网络 I/O 异常：${e.message ?: "未知原因"}")
            }

            val status = response.statusCode()
            if (status in 300..399) {
                response.bodyStream().close()
                val location = response.header("Location")
                    ?: throw FetchException("HTTP $status 重定向缺少 Location 头")
                if (++redirects > MAX_REDIRECTS) {
                    throw FetchException("重定向次数过多（超过 $MAX_REDIRECTS 次）")
                }
                current = runCatching { URI(current).resolve(location).toString() }
                    .getOrElse { throw FetchException("重定向地址无法解析：$location") }
                blockedReason(current)?.let { throw FetchException(it) }
                continue
            }
            if (status >= 400) {
                response.bodyStream().close()
                FileLogger.e(TAG, "HTTP 状态码异常: $status - $current")
                throw FetchException("HTTP $status: ${response.statusMessage().ifBlank { "无状态描述" }}")
            }
            val bytes = response.bodyAsBytes()
            val xml = response.contentType()?.let(XML_CONTENT_TYPE::matches) == true
            return FetchResponse(bytes, response.charset(), response.url().toExternalForm(), xml)
        }
    }

    /** 把抓取过程中的失败包装成携带具体信息的异常，以便回传给 AI 而非模糊提示。 */
    private class FetchException(val detail: String) : RuntimeException(detail) {
        fun detailedMessage(url: String): String = "抓取 $url 失败：$detail"
    }
}
