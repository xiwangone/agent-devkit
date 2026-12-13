import approval.SessionApprovalScope
import browser.BrowserController
import browser.BrowserStore
import browser.NativeBrowserHost
import browser.NativeEngine
import browser.compareVersionNames
import browser.pickLatestVersionName
import web.WebServerConfig
import web.accessibleAddresses
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 0.29.0 实机反馈：审批作用域、WebView 诚实口径、地址枚举失败提示。 */
class Feedback029DesktopTest {

    @Test
    fun sessionApprovalDoesNotLeakAcrossSessions() {
        val scope = SessionApprovalScope()
        scope.bind("s1")
        assertFalse(scope.isAllowed())
        scope.allowCurrent()
        assertTrue(scope.isAllowed())
        // 切换会话即失效；新建会话同理；切回原会话也不恢复。
        scope.bind("s2")
        assertFalse(scope.isAllowed())
        scope.bind("s1")
        assertFalse(scope.isAllowed())
        scope.allowCurrent()
        assertTrue(scope.isAllowed())
        scope.reset()
        assertFalse(scope.isAllowed())
        // 无当前会话时 allowCurrent 不记录。
        val empty = SessionApprovalScope()
        empty.allowCurrent()
        assertFalse(empty.isAllowed())
    }

    @Test
    fun webView2VersionPickUsesNumericCompare() {
        assertTrue(compareVersionNames("100.0.1", "99.0.9") > 0)
        assertTrue(compareVersionNames("9.1", "10.0") < 0)
        assertEquals(
            "131.0.2903.86",
            pickLatestVersionName(listOf("99.0.1", "131.0.2903.86", "100.0.2")),
        )
        assertEquals(null, pickLatestVersionName(emptyList()))
    }

    @Test
    fun edgeOnlyLabelDoesNotClaimWebView2Runtime() {
        val edgeOnly = NativeEngine.WebView2("", "C:/Edge/msedge.exe")
        assertTrue(edgeOnly.label.contains("未检测到 WebView2 Runtime"))
        val withRuntime = NativeEngine.WebView2("C:/EdgeWebView/131", "C:/Edge/msedge.exe")
        assertTrue(withRuntime.label.contains("WebView2 Runtime 已安装"))
        assertTrue(withRuntime.label.contains("Edge 应用窗口"))
    }

    @Test
    fun sendCommandChecksSupportBeforeProcess() {
        val dir = Files.createTempDirectory("yao-029-host")
        // 宿主未启动时，Windows 不支持命令应报不支持而非「未运行」。
        val winHost = NativeBrowserHost(
            NativeEngine.WebView2("", "C:/Edge/msedge.exe"), dir,
        )
        val winResult = winHost.sendCommand(mapOf("action" to "zoom", "zoom" to "1.5"))
        assertTrue(winResult.isFailure)
        assertTrue(winResult.exceptionOrNull()!!.message!!.contains("不支持进程内命令"))
        val unavailable = NativeBrowserHost(NativeEngine.Unavailable("无引擎原因"), dir)
        assertTrue(
            unavailable.sendCommand(mapOf("action" to "back"))
                .exceptionOrNull()!!.message!!.contains("无引擎原因"),
        )
    }

    @Test
    fun setZoomAndPageTextFailExplicitlyOnWindowsHost() {
        val dir = Files.createTempDirectory("yao-029-ctrl")
        val controller = BrowserController(
            BrowserStore(dir.resolve("browser.json").toFile()),
            dir,
            dir.resolve("downloads"),
            engineProvider = { NativeEngine.WebView2("", "C:/Edge/msedge.exe") },
        )
        val zoom = controller.setZoom(1.5)
        assertTrue(zoom.isFailure)
        assertTrue(zoom.exceptionOrNull()!!.message!!.contains("不支持进程内命令"))
        // 失败不改本地缩放，不假装生效。
        assertEquals(1.0, controller.tabs.active.zoom)
        val text = controller.pageText()
        assertTrue(text.isFailure)
        assertTrue(text.exceptionOrNull()!!.message!!.contains("不支持取页面文本"))
    }

    @Test
    fun accessibleAddressesEnumerationFailureWarns() {
        yao.UserWarnings.drain()
        val urls = accessibleAddresses(
            WebServerConfig(port = 8765, lan = true, token = "t"),
            interfaces = { throw RuntimeException("枚举炸了") },
        )
        assertEquals(listOf("http://127.0.0.1:8765/"), urls)
        val warnings = yao.UserWarnings.drain()
        assertTrue(warnings.any { it.contains("网卡地址枚举失败") }, warnings.toString())
    }
}
