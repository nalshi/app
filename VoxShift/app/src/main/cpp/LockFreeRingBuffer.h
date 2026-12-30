#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <array>

namespace voxshift {

/**
 * Wait-free, lock-free Single-Producer Single-Consumer (SPSC) Ring Buffer.
 *
 * Capacity MUST be a power of 2 for branchless bitmask wraparound.
 * Read and write atomic indices are isolated on separate 64-byte cache lines
 * to prevent false sharing between the Oboe real-time thread and the AI /
 * Shizuku pipe consumer thread on Snapdragon 8 Gen 1's heterogeneous cores.
 */
template <typename T, size_t CapacityPow2>
class LockFreeRingBuffer {
    static_assert((CapacityPow2 & (CapacityPow2 - 1)) == 0,
                  "LockFreeRingBuffer capacity must be a power of two");
    static_assert(CapacityPow2 >= 2, "Capacity must be at least 2");

public:
    LockFreeRingBuffer() = default;
    LockFreeRingBuffer(const LockFreeRingBuffer&) = delete;
    LockFreeRingBuffer& operator=(const LockFreeRingBuffer&) = delete;

    static constexpr size_t capacity() noexcept { return CapacityPow2; }

    void reset() noexcept {
        readIdx_.store(0, std::memory_order_relaxed);
        writeIdx_.store(0, std::memory_order_relaxed);
        overrunCount_.store(0, std::memory_order_relaxed);
        underrunCount_.store(0, std::memory_order_relaxed);
    }

    size_t readAvailable() const noexcept {
        const size_t w = writeIdx_.load(std::memory_order_acquire);
        const size_t r = readIdx_.load(std::memory_order_relaxed);
        return w - r;
    }

    size_t writeAvailable() const noexcept {
        const size_t w = writeIdx_.load(std::memory_order_relaxed);
        const size_t r = readIdx_.load(std::memory_order_acquire);
        return CapacityPow2 - (w - r);
    }

    /**
     * Pushes up to `count` items. Never blocks, never allocates.
     * Returns actual number of items written; increments overrun counter if truncated.
     */
    size_t push(const T* src, size_t count) noexcept {
        const size_t w = writeIdx_.load(std::memory_order_relaxed);
        const size_t r = readIdx_.load(std::memory_order_acquire);
        const size_t avail = CapacityPow2 - (w - r);
        const size_t toWrite = std::min(count, avail);

        if (toWrite < count) {
            overrunCount_.fetch_add(1, std::memory_order_relaxed);
        }
        if (toWrite == 0) {
            return 0;
        }

        const size_t start = w & kMask;
        const size_t firstChunk = std::min(toWrite, CapacityPow2 - start);
        std::memcpy(&buffer_[start], src, firstChunk * sizeof(T));

        const size_t secondChunk = toWrite - firstChunk;
        if (secondChunk > 0) {
            std::memcpy(&buffer_[0], src + firstChunk, secondChunk * sizeof(T));
        }

        writeIdx_.store(w + toWrite, std::memory_order_release);
        return toWrite;
    }

    /**
     * Pops up to `count` items into `dst`. Never blocks, never allocates.
     * Returns actual number of items read; increments underrun counter if short.
     */
    size_t pop(T* dst, size_t count) noexcept {
        const size_t r = readIdx_.load(std::memory_order_relaxed);
        const size_t w = writeIdx_.load(std::memory_order_acquire);
        const size_t avail = w - r;
        const size_t toRead = std::min(count, avail);

        if (toRead < count) {
            underrunCount_.fetch_add(1, std::memory_order_relaxed);
        }
        if (toRead == 0) {
            return 0;
        }

        const size_t start = r & kMask;
        const size_t firstChunk = std::min(toRead, CapacityPow2 - start);
        std::memcpy(dst, &buffer_[start], firstChunk * sizeof(T));

        const size_t secondChunk = toRead - firstChunk;
        if (secondChunk > 0) {
            std::memcpy(dst + firstChunk, &buffer_[0], secondChunk * sizeof(T));
        }

        readIdx_.store(r + toRead, std::memory_order_release);
        return toRead;
    }

    /** Discards up to `count` oldest items (useful for latency drift recovery). */
    size_t skip(size_t count) noexcept {
        const size_t r = readIdx_.load(std::memory_order_relaxed);
        const size_t w = writeIdx_.load(std::memory_order_acquire);
        const size_t toSkip = std::min(count, w - r);
        readIdx_.store(r + toSkip, std::memory_order_release);
        return toSkip;
    }

    uint64_t getOverrunCount() const noexcept {
        return overrunCount_.load(std::memory_order_relaxed);
    }

    uint64_t getUnderrunCount() const noexcept {
        return underrunCount_.load(std::memory_order_relaxed);
    }

private:
    static constexpr size_t kMask = CapacityPow2 - 1;

    std::array<T, CapacityPow2> buffer_{};

    alignas(64) std::atomic<size_t> writeIdx_{0};
    alignas(64) std::atomic<size_t> readIdx_{0};
    alignas(64) std::atomic<uint64_t> overrunCount_{0};
    alignas(64) std::atomic<uint64_t> underrunCount_{0};
};

} // namespace voxshift
