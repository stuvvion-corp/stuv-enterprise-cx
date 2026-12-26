package org.stuvvion.cx.shared.adapter

import java.net.InetAddress

/** Direcciones de la propia red: CX nunca se conecta a ellas porque alguien las escriba en una pantalla. */
fun InetAddress.internal(): Boolean = isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress || isMulticastAddress || (address.size == 16 && (address[0].toInt() and 0xFE) == 0xFC) ||
    (address.size == 4 && address[0].toInt() == 100 && (address[1].toInt() and 0xC0) == 64)
