package com.ditchoom.webrtc.ice

import kotlinx.coroutines.CoroutineDispatcher

/** Where a call that takes the system some milliseconds is made: opening files, listing the interfaces, making keys. */
internal expect val blockingThreads: CoroutineDispatcher

/**
 * Where one shared port is read and its datagrams are handed to their sessions, which never waits for anything but the port. It has one thread while
 * there is something to read, and no other work can keep that from it: not what fills [kotlinx.coroutines.Dispatchers.Default], nor what fills
 * `Dispatchers.IO`, whose limited views have threads beside its own.
 */
internal expect fun portReading(): CoroutineDispatcher
