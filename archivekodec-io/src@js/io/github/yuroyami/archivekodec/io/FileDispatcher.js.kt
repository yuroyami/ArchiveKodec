package io.github.yuroyami.archivekodec.io

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val fileDispatcher: CoroutineDispatcher get() = Dispatchers.Default
