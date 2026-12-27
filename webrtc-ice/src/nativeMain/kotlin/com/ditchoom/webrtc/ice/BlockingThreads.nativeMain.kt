package com.ditchoom.webrtc.ice

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val blockingThreads: CoroutineDispatcher = Dispatchers.IO // UnseamedEntropy: this is the seam

internal actual fun portReading(): CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1) // UnseamedEntropy: this is the seam
