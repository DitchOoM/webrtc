package com.ditchoom.webrtc

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow

/**
 * What happens in a connection, handed out once each and in order. It is kept from the start until somebody reads it, so nothing is missed
 * by reading late.
 *
 * It is no [Flow]: that may be collected by many, and here each would get a part. One reader at a time takes the events; when it has
 * stopped, the next one goes on where it was.
 */
public interface EventQueue<out E> {
    /**
     * Hands every event to [collector], until the connection is over.
     *
     * @throws EventQueueInUseException when somebody else is reading. That one is not disturbed.
     */
    public suspend fun collect(collector: FlowCollector<E>)

    /** The same as a [Flow], for its operators. It takes the events out as [collect] does, and its second collection at a time throws. */
    public fun consumeAsFlow(): Flow<E> = flow { collect(this) }
}

/** A second reader came to an [EventQueue] that has one. */
public class EventQueueInUseException : IllegalStateException("somebody is reading these events already, and each is handed out once")

/** The events of [source], which must hand each out once itself. */
internal class SingleReader<out E>(
    private val source: Flow<E>,
) : EventQueue<E> {
    private enum class Reading { Nobody, Somebody }

    private val reading = MutableStateFlow(Reading.Nobody)

    override suspend fun collect(collector: FlowCollector<E>) {
        if (!reading.compareAndSet(Reading.Nobody, Reading.Somebody)) throw EventQueueInUseException()
        try {
            source.collect(collector)
        } finally {
            reading.value = Reading.Nobody
        }
    }
}
