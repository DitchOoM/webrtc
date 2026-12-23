package com.ditchoom.webrtc.ice

import kotlinx.coroutines.CoroutineDispatcher

/** Where a call that takes the system some milliseconds is made: opening files, listing the interfaces, making keys. */
internal expect val blockingThreads: CoroutineDispatcher
