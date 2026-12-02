package com.frpdock.core

import com.frpdock.core.model.Phase
import com.frpdock.core.model.ProxyStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class TunnelStatusTest {

    private fun running() = ProxyStatus(name = "t", type = "tcp", status = "running", err = "", remoteAddr = "1.2.3.4:1")
    private fun error() = ProxyStatus(name = "t", type = "tcp", status = "start error", err = "port used", remoteAddr = "")

    @Test
    fun `关掉的隧道就是关闭，不是故障`() {
        assertEquals(TunnelState.DISABLED, TunnelStatus.derive(false, null, Phase.FAILED))
        assertEquals(TunnelState.DISABLED, TunnelStatus.derive(false, error(), Phase.ONLINE))
        assertEquals(Phase.STOPPED, TunnelState.DISABLED.phase)
    }

    @Test
    fun `服务器没登录时不冒充启动中`() {
        // 这是分层的核心：以前这里算出来是 STARTING，用户就一直等。
        assertEquals(TunnelState.SERVER_DOWN, TunnelStatus.derive(true, null, Phase.STOPPED))
        assertEquals(TunnelState.SERVER_FAILED, TunnelStatus.derive(true, null, Phase.FAILED))
        assertEquals(TunnelState.SERVER_CONNECTING, TunnelStatus.derive(true, null, Phase.RECONNECTING))
        assertEquals(TunnelState.SERVER_CONNECTING, TunnelStatus.derive(true, null, Phase.STARTING))
    }

    @Test
    fun `已登录但代理还没出现是注册中`() {
        assertEquals(TunnelState.REGISTERING, TunnelStatus.derive(true, null, Phase.ONLINE))
        assertEquals("注册中", TunnelState.REGISTERING.label)
    }

    @Test
    fun `代理自身的状态优先于服务器相位`() {
        // frpc 说 running 就是在线，哪怕服务器相位还没来得及刷新。
        assertEquals(TunnelState.ONLINE, TunnelStatus.derive(true, running(), Phase.RECONNECTING))
        assertEquals(TunnelState.FAILED, TunnelStatus.derive(true, error(), Phase.ONLINE))
    }

    @Test
    fun `每个状态都有文案与相位`() {
        for (st in TunnelState.entries) {
            assertEquals(true, st.label.isNotBlank())
        }
        assertEquals(Phase.STOPPED, TunnelState.SERVER_DOWN.phase)
        assertEquals(Phase.FAILED, TunnelState.SERVER_FAILED.phase)
    }
}
