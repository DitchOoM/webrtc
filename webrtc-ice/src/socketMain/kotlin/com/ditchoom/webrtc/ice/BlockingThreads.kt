package com.ditchoom.webrtc.ice

import kotlinx.coroutines.CoroutineDispatcher

/** Where a call that takes the system some milliseconds is made: opening files, listing the interfaces, making keys. */
internal expect val blockingThreads: CoroutineDispatcher

/** Where a shared port is read and its datagrams are handed to their sessions, which never waits for anything but the port. */
internal expect val portReading: CoroutineDispatcher
