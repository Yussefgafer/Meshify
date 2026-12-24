package com.p2p.meshify.core.network.lan

import com.p2p.meshify.core.util.Logger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/**
 * Connection pool manager with lifecycle handling.
 * 
 * Responsibilities:
 * - Manage active connections with thread-safe operations
 * - Pool size limiting with semaphore
 * - Idle connection cleanup
 * - Connection pre-warming
 * 
 * Thread Safety:
 * - ConcurrentHashMap for active connections
 * - Per-connection Mutex for fine-grained locking
 * - Semaphore for pool size limiting
 */
class ConnectionPool {
    
    companion object {
        const val IDLE_TIMEOUT_MS = 5 * 60 * 1000L // 5 minutes
        private const val CLEANUP_INTERVAL_MS = 60 * 1000L // 1 minute
        private const val MAX_POOL_SIZE = 100 // Increased from 50 to support more concurrent connections
    }
    
    // Thread-safe map for active connections
    private val activeConnections = ConcurrentHashMap<String, PooledSocket>()
    
    // Per-connection locks to avoid global contention
    private val connectionLocks = ConcurrentHashMap<String, Mutex>()
    
    // Semaphore to limit max pool size
    private val poolSemaphore = Semaphore(MAX_POOL_SIZE)
    
    /**
     * Gets or creates a per-connection Mutex.
     */
    fun getOrCreateConnectionLock(peerId: String): Mutex {
        return connectionLocks.computeIfAbsent(peerId) { Mutex() }
    }
    
    /**
     * Gets an existing connection or null if not found.
     */
    fun getConnection(peerId: String): Socket? {
        return activeConnections[peerId]?.socket
    }

    /**
     * Returns the pooled wrapper itself so a caller that later removes the
     * entry can use identity-safe [removePooledSocket] instead of the
     * key-based [removeConnection], which may hit a newer replacement.
     */
    internal fun getPooledConnection(peerId: String): PooledSocket? {
        return activeConnections[peerId]
    }
    
    /**
     * Checks if a connection exists and is valid.
     */
    fun hasValidConnection(peerId: String): Boolean {
        val pooledSocket = activeConnections[peerId]
        return pooledSocket?.socket?.isConnected == true && !pooledSocket.socket.isClosed
    }
    
    /**
     * Adds a new connection to the pool.
     * If an entry already exists for [peerId] (mutual-connect race), the old
     * socket is closed and its permit released so the pool cannot drain.
     *
     * @param peerId Peer identifier
     * @param socket Socket to add
     * @return the stored PooledSocket, or null if pool is full
     */
    internal fun addConnection(peerId: String, socket: Socket): PooledSocket? {
        // Check pool size before adding
        if (!poolSemaphore.tryAcquire()) {
            Logger.w("ConnectionPool -> Pool full ($MAX_POOL_SIZE), rejecting connection for $peerId")
            return null
        }

        val pooledSocket = PooledSocket(socket)
        val replaced = activeConnections.put(peerId, pooledSocket)
        if (replaced != null) {
            try {
                replaced.socket.close()
            } catch (e: Exception) {
                Logger.e("ConnectionPool -> Failed to close replaced socket for $peerId", e)
            }
            poolSemaphore.release()
            Logger.d("ConnectionPool -> Replaced existing connection for $peerId")
        } else {
            Logger.d("ConnectionPool -> Added connection for $peerId")
        }
        return pooledSocket
    }
    
    /**
     * Removes a connection from the pool.
     *
     * @param peerId Peer identifier
     * @param closeSocket If true, closes the socket
     * @param releasePermit If true, releases the semaphore permit (should be false if permit wasn't acquired)
     */
    fun removeConnection(peerId: String, closeSocket: Boolean = true, releasePermit: Boolean = true) {
        activeConnections.remove(peerId)?.let { pooledSocket ->
            if (closeSocket) {
                try {
                    pooledSocket.socket.close()
                    Logger.d("ConnectionPool -> Removed and closed connection for $peerId")
                } catch (e: Exception) {
                    Logger.e("ConnectionPool -> Failed to close socket for $peerId", e)
                }
            } else {
                Logger.d("ConnectionPool -> Removed connection for $peerId (not closing)")
            }
            if (releasePermit) {
                poolSemaphore.release()
            }
            cleanupConnectionLock(peerId)
        }
    }

    /**
     * Removes a connection only if [expected] is still the mapped entry.
     * Key-based removal can hit a newer replacement (added while the old
     * reader loop was still winding down); this variant makes that race safe.
     */
    internal fun removePooledSocket(peerId: String, expected: PooledSocket, closeSocket: Boolean) {
        if (activeConnections.remove(peerId, expected)) {
            if (closeSocket) {
                try {
                    expected.socket.close()
                    Logger.d("ConnectionPool -> Removed and closed connection for $peerId")
                } catch (e: Exception) {
                    Logger.e("ConnectionPool -> Failed to close socket for $peerId", e)
                }
            }
            poolSemaphore.release()
            cleanupConnectionLock(peerId)
        }
    }
    
    /**
     * Updates the last used timestamp for a connection.
     */
    fun updateLastUsed(peerId: String) {
        activeConnections[peerId]?.lastUsedAt = System.currentTimeMillis()
    }
    
    /**
     * Marks a connection as in use or not in use.
     */
    fun setConnectionInUse(peerId: String, inUse: Boolean) {
        activeConnections[peerId]?.isInUse = inUse
    }
    
    /**
     * Cleans up idle connections that haven't been used recently.
     * Skips connections that are currently in use.
     * 
     * @return Number of connections cleaned up
     */
    fun cleanupIdleConnections(): Int {
        val now = System.currentTimeMillis()
        val toRemove = mutableListOf<String>()
        
        // First pass: collect keys to remove
        for ((key, pooledSocket) in activeConnections) {
            val idleTime = now - pooledSocket.lastUsedAt
            if (idleTime > IDLE_TIMEOUT_MS && !pooledSocket.isInUse) {
                toRemove.add(key)
            }
        }
        
        // Second pass: remove and close (identity-safe so a replacement
        // added between snapshot and removal is never touched)
        var cleanedCount = 0
        toRemove.forEach { key ->
            activeConnections[key]?.let { pooledSocket ->
                removePooledSocket(key, pooledSocket, closeSocket = true)
                cleanedCount++
            }
        }
        
        if (cleanedCount > 0) {
            Logger.d("ConnectionPool -> Cleaned up $cleanedCount idle connections")
        }
        
        return cleanedCount
    }
    
    /**
     * Gets all active connection keys for iteration.
     * Internal use only — returns map of PooledSocket for pool management.
     */
    internal fun getActiveConnections(): Map<String, PooledSocket> {
        return activeConnections.toMap()
    }

    /**
     * Gets the number of active connections.
     */
    fun getActiveConnectionCount(): Int = activeConnections.size

    /**
     * Cleans up a connection lock to prevent memory leak.
     */
    private fun cleanupConnectionLock(peerId: String) {
        connectionLocks.remove(peerId)
    }
    
    /**
     * Clears all connections (for shutdown).
     * Uses drainPermits() to safely reset the semaphore regardless of
     * how many permits were already released by removeConnection().
     */
    fun clearAll() {
        val entries = activeConnections.toList()
        entries.forEach { (key, pooledSocket) ->
            try {
                pooledSocket.socket.close()
            } catch (e: Exception) {
                Logger.e("ConnectionPool -> Failed to close socket: $key", e)
            }
        }
        activeConnections.clear()
        // drainPermits() acquires all available permits, returning the count.
        // We then release back to MAX_POOL_SIZE to reset cleanly.
        // This is safe even if removeConnection() already released some permits,
        // because we drain whatever remains and restore the full amount.
        poolSemaphore.drainPermits()
        poolSemaphore.release(MAX_POOL_SIZE)
        connectionLocks.clear()
        Logger.d("ConnectionPool -> Cleared all connections, semaphore reset to $MAX_POOL_SIZE")
    }
}
