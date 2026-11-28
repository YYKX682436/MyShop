package aikayun.muchen.shop

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.net.HttpURLConnection
import java.net.URL

/** Loads the actual built storefront through the local, isolated test backend. */
class DesktopTouchFixtureActivity : ShopActivity() {
    override fun authorityClient() = object : AuthorityClient() {
        override fun resolve(origin: String): Authorization = if(origin=="https://touch.fixture.test/") Authorization.Allowed() else Authorization.Denied("not_authorized")
    }
    override fun interceptResource(request: WebResourceRequest): WebResourceResponse {
        if(request.url.host!="touch.fixture.test" || request.method!="GET")
            return WebResourceResponse("text/plain","UTF-8",403,"Forbidden",emptyMap(),java.io.ByteArrayInputStream(byteArrayOf()))
        val url=URL("http://127.0.0.1:"+(if(request.url.path.orEmpty().startsWith("/api/")) "18723" else "18722")+request.url.encodedPath+(request.url.encodedQuery?.let { "?$it" } ?: ""))
        val connection=url.openConnection() as HttpURLConnection
        connection.connectTimeout=5000;connection.readTimeout=15000;connection.instanceFollowRedirects=false
        request.requestHeaders.filterKeys { it.lowercase() !in setOf("host","accept-encoding","connection","if-none-match","if-modified-since") }.forEach { (k,v)->connection.setRequestProperty(k,v) }
        connection.setRequestProperty("Host","touch.fixture.test")
        val code=connection.responseCode
        val data=(if(code<400) connection.inputStream else connection.errorStream)?.readBytes() ?: byteArrayOf()
        val mime=connection.contentType?.substringBefore(';') ?: "application/octet-stream"
        val headers=connection.headerFields.filterKeys { it!=null }.mapValues { it.value.joinToString(",") }.filterKeys { it.lowercase() !in setOf("content-type","content-encoding","transfer-encoding","content-length") }
        connection.disconnect()
        return WebResourceResponse(mime,"UTF-8",code,if(code<400) "OK" else "Error",headers,java.io.ByteArrayInputStream(data))
    }
}
