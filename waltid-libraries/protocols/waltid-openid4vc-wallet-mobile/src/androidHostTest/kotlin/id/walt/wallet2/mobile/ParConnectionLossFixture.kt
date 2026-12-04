package id.walt.wallet2.mobile

import java.net.SocketException

internal actual fun parConnectionLossForTest(): Exception = SocketException("Connection reset")
