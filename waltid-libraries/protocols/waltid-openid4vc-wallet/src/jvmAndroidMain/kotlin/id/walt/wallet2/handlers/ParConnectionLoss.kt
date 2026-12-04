package id.walt.wallet2.handlers

import java.net.SocketException

internal actual fun Exception.isParConnectionLoss(): Boolean = this is SocketException
