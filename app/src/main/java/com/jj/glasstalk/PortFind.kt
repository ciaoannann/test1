package com.jj.glasstalk

import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel

/**
 * 0.86.4：眼鏡重開機以後，無線偵錯的門號會換。平常是眼鏡上的小幫手報過來，12-27 那一段沒起來，手機就一直敲舊的。
 * 這裡只對「眼鏡自己那個位址」一個一個門敲，看哪幾扇是開的。只敲門（連得上就馬上掛掉），不送任何東西；不碰別的位址。
 * 不碰 Android，可以在電腦上測。
 */
object PortFind {
    /** 安卓給無線偵錯的門號落在這一段。 */
    const val FROM = 30_000
    const val TO = 60_999

    fun open(host: String, from: Int = FROM, to: Int = TO, limitMs: Long = 25_000L, batch: Int = 200, waitMs: Long = 700L): List<Int> {
        val found = ArrayList<Int>()
        val end = System.nanoTime() + limitMs * 1_000_000L
        var next = from
        while (next <= to && System.nanoTime() < end) {
            val sel = Selector.open()
            val all = ArrayList<SocketChannel>()
            var pending = 0
            try {
                while (next <= to && pending < batch) {
                    val p = next++
                    val ch = SocketChannel.open()
                    all.add(ch)
                    ch.configureBlocking(false)
                    try {
                        if (ch.connect(InetSocketAddress(host, p))) found.add(p)
                        else { ch.register(sel, SelectionKey.OP_CONNECT, p); pending++ }
                    } catch (_: java.io.IOException) {
                    }
                }
                val t = System.nanoTime() + waitMs * 1_000_000L
                while (pending > 0) {
                    val left = (t - System.nanoTime()) / 1_000_000L
                    if (left <= 0) break
                    sel.select(left)
                    val it = sel.selectedKeys().iterator()
                    while (it.hasNext()) {
                        val k = it.next(); it.remove()
                        try { if ((k.channel() as SocketChannel).finishConnect()) found.add(k.attachment() as Int) } catch (_: java.io.IOException) {}
                        k.cancel(); pending--
                    }
                }
            } finally {
                for (c in all) try { c.close() } catch (_: Throwable) {}
                try { sel.close() } catch (_: Throwable) {}
            }
        }
        return found.sorted()
    }
}
