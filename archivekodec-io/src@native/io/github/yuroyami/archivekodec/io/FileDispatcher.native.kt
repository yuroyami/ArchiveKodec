package io.github.yuroyami.archivekodec.io

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val fileDispatcher: CoroutineDispatcher get() = Dispatchers.IO
