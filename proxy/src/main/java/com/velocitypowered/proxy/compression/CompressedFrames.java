/*
 * Copyright (C) 2018-2023 Velocity Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.velocitypowered.proxy.compression;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.zip.CRC32C;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Keeps the compressed form of large packets that are sent byte for byte the same to more than
 * one player, such as chunks, so the same bytes are not compressed again for every player. A
 * packet is stored the second time it is seen, and a stored copy is only handed out after an
 * exact comparison of the uncompressed contents.
 */
public final class CompressedFrames {

  /**
   * Packets smaller than this are always compressed normally.
   */
  public static final int MIN_BYTES = 2048;
  private static final int SEEN_SLOTS = 1 << 16;
  private static final long IDLE_NANOS = 30_000_000_000L;
  private static final int ENTRY_OVERHEAD = 96;

  private static final ConcurrentHashMap<Long, Entry> ENTRIES = new ConcurrentHashMap<>();
  private static final AtomicLongArray SEEN = new AtomicLongArray(SEEN_SLOTS);
  private static final AtomicLong HELD = new AtomicLong();
  private static final AtomicBoolean SWEEPING = new AtomicBoolean();
  private static final AtomicLong REUSED = new AtomicLong();
  private static final AtomicLong COMPRESSED = new AtomicLong();

  private CompressedFrames() {
  }

  /**
   * Computes the lookup key of an uncompressed packet.
   *
   * @param frame the buffer holding the packet
   * @param from the index of the first byte
   * @param length the number of bytes
   * @return the key
   */
  public static long key(final ByteBuf frame, final int from, final int length) {
    final CRC32C crc = new CRC32C();
    crc.update(frame.nioBuffer(from, length));
    return ((long) length << 32) | crc.getValue();
  }

  /**
   * Looks up the stored compressed form of a packet.
   *
   * @param key the key from {@link #key(ByteBuf, int, int)}
   * @param frame the buffer holding the uncompressed packet
   * @param from the index of the first byte
   * @param length the number of bytes
   * @return the compressed bytes, or {@code null} if this exact packet is not stored
   */
  public static byte @Nullable [] find(final long key, final ByteBuf frame, final int from,
      final int length) {
    final Entry entry = ENTRIES.get(key);
    if (entry == null || entry.plain.length != length
        || !ByteBufUtil.equals(frame, from, entry.plainView, 0, length)) {
      COMPRESSED.incrementAndGet();
      return null;
    }
    entry.used = System.nanoTime();
    REUSED.incrementAndGet();
    return entry.packed;
  }

  /**
   * Tells whether a packet that was just compressed is worth storing, which is the case from
   * the second time its key is seen.
   *
   * @param key the key of the packet
   * @return whether to store it
   */
  public static boolean wanted(final long key) {
    final int slot = (int) (key ^ (key >>> 32)) & (SEEN_SLOTS - 1);
    return SEEN.getAndSet(slot, key) == key;
  }

  /**
   * Stores the compressed form of a packet.
   *
   * @param key the key of the packet
   * @param frame the buffer holding the uncompressed packet
   * @param from the index of the first uncompressed byte
   * @param length the number of uncompressed bytes
   * @param packed the buffer holding the compressed packet
   * @param packedFrom the index of the first compressed byte
   * @param packedLength the number of compressed bytes
   * @param limit the most bytes the store may hold
   */
  public static void keep(final long key, final ByteBuf frame, final int from, final int length,
      final ByteBuf packed, final int packedFrom, final int packedLength, final long limit) {
    final byte[] plain = new byte[length];
    frame.getBytes(from, plain);
    final byte[] compressed = new byte[packedLength];
    packed.getBytes(packedFrom, compressed);
    final Entry entry = new Entry(plain, compressed);
    final Entry before = ENTRIES.put(key, entry);
    final long held = HELD.addAndGet(entry.size() - (before == null ? 0 : before.size()));
    if (held > limit) {
      sweep(limit);
    }
  }

  /**
   * Drops every stored packet and resets the counters.
   */
  public static void clear() {
    ENTRIES.clear();
    HELD.set(0L);
    REUSED.set(0L);
    COMPRESSED.set(0L);
  }

  private static void sweep(final long limit) {
    if (!SWEEPING.compareAndSet(false, true)) {
      return;
    }
    try {
      final long now = System.nanoTime();
      for (final Map.Entry<Long, Entry> held : ENTRIES.entrySet()) {
        final Entry entry = held.getValue();
        if (now - entry.used > IDLE_NANOS && ENTRIES.remove(held.getKey(), entry)) {
          HELD.addAndGet(-entry.size());
        }
      }
      if (HELD.get() > limit - (limit >> 2)) {
        long oldest = 0L;
        for (final Entry entry : ENTRIES.values()) {
          oldest = Math.max(oldest, now - entry.used);
        }
        final long cut = oldest >> 1;
        for (final Map.Entry<Long, Entry> held : ENTRIES.entrySet()) {
          final Entry entry = held.getValue();
          if (now - entry.used >= cut && ENTRIES.remove(held.getKey(), entry)) {
            HELD.addAndGet(-entry.size());
          }
        }
      }
    } finally {
      SWEEPING.set(false);
    }
  }

  /**
   * Returns the number of stored packets.
   *
   * @return the number of stored packets
   */
  public static int entries() {
    return ENTRIES.size();
  }

  /**
   * Returns the number of bytes the store holds.
   *
   * @return the bytes held
   */
  public static long held() {
    return HELD.get();
  }

  /**
   * Returns how many large packets were written from the store.
   *
   * @return the number of reused packets
   */
  public static long reused() {
    return REUSED.get();
  }

  /**
   * Returns how many large packets had to be compressed.
   *
   * @return the number of compressed packets
   */
  public static long compressed() {
    return COMPRESSED.get();
  }

  private static final class Entry {

    final byte[] plain;
    final ByteBuf plainView;
    final byte[] packed;
    volatile long used = System.nanoTime();

    Entry(final byte[] plain, final byte[] packed) {
      this.plain = plain;
      this.plainView = Unpooled.wrappedBuffer(plain);
      this.packed = packed;
    }

    long size() {
      return (long) this.plain.length + this.packed.length + ENTRY_OVERHEAD;
    }
  }
}
