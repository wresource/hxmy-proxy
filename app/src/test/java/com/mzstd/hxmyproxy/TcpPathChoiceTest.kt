package com.mzstd.hxmyproxy

import android.net.Network
import com.mzstd.hxmyproxy.core.model.EgressNetworkChoice
import com.mzstd.hxmyproxy.core.network.SystemDnsLookup
import com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider
import com.mzstd.hxmyproxy.core.security.EgressGuard
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

/** Deterministic slow first address. Exercise the public connector and its real race/cache,
 * controlling only platform DNS, network handles and the duration of the dial system call. */
class TcpPathChoiceTest {
    @Test(timeout = 20_000) fun sameOriginReusesSuccessfulPeerOnlyInTheValidatedAnswerAndRoute() = runBlocking {
        val a=InetAddress.getByName("192.0.2.11");val b=InetAddress.getByName("192.0.2.12")
        val attempts=CopyOnWriteArrayList<InetAddress>();val lookups=AtomicInteger()
        var usable=b;var denied:InetAddress?=null
        val factory=mockk<SocketFactory>()
        every { factory.createSocket() } answers { object:Socket() {
            private val stop=CountDownLatch(1);private var actual:InetAddress?=null
            override fun connect(endpoint:SocketAddress?,timeout:Int) {
                val address=(endpoint as InetSocketAddress).address;attempts+=address
                if(address!=usable){check(stop.await(4,TimeUnit.SECONDS));throw SocketException("losing dial closed")};actual=address
            }
            override fun getInetAddress()=actual
            override fun close(){stop.countDown();super.close()}
        } }
        val net=mockk<Network>(relaxed=true){ every { networkHandle } returns 17L;every { socketFactory } returns factory }
        val provider=mockk<UnderlyingNetworkProvider>(relaxed=true){every { current() } returns net;every { egressSelection() } returns UnderlyingNetworkProvider.EgressSelection(EgressNetworkChoice.VPN,net)}
        val guard=object:EgressGuard{override fun isAllowed(addr: InetAddress)=addr!=denied}
        val c=testConnector(guard,underlyingNetworkProvider=provider,systemDns=SystemDnsLookup{_,_->lookups.incrementAndGet();listOf(a,b)}).apply {backupDnsEnabled=false}
        suspend fun dial(host:String="mail.example",port:Int=443,direct:Boolean=false): List<InetAddress> {
            attempts.clear();val started=System.nanoTime()
            c.connect(host,port,direct).use { assertEquals(usable,it.inetAddress) }
            println("QA_TCP host=$host port=$port direct=$direct attempts=${attempts.size} ms=${(System.nanoTime()-started)/1_000_000}")
            return attempts.toList()
        }
        try {
            assertEquals(listOf(a,b),dial());assertEquals(listOf(b),dial());assertEquals(1,lookups.get())
            assertEquals(listOf(a,b),dial(port=8443));assertEquals(listOf(a,b),dial(host="other.example"))
            assertEquals(listOf(a,b),dial(direct=true));c.clearDnsCache();assertEquals(listOf(a,b),dial())
            usable=a;assertEquals(listOf(b,a),dial());assertEquals(listOf(a),dial())
            denied=a;usable=b;assertEquals(listOf(b),dial())
        } finally { c.cancelPendingDns() }
    }
}
