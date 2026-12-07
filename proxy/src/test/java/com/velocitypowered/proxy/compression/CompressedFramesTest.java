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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.velocitypowered.natives.compression.JavaVelocityCompressor;
import com.velocitypowered.proxy.protocol.netty.MinecraftCompressorAndLengthEncoder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

class CompressedFramesTest {

  private static byte[] packet(final int seed) {
    final byte[] bytes = new byte[8192];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) ((i * 31 + seed) % 17);
    }
    return bytes;
  }

  private static byte[] wire(final EmbeddedChannel channel, final byte[] packet) {
    channel.writeOutbound(Unpooled.wrappedBuffer(packet));
    final ByteBuf encoded = channel.readOutbound();
    try {
      return ByteBufUtil.getBytes(encoded);
    } finally {
      encoded.release();
    }
  }

  private static EmbeddedChannel channel(final long reuseBytes) {
    return new EmbeddedChannel(new MinecraftCompressorAndLengthEncoder(
        256, JavaVelocityCompressor.FACTORY.create(6), 16, false, reuseBytes));
  }

  @Test
  void repeatedPacketIsStoredOnSecondSightAndWrittenUnchanged() {
    CompressedFrames.clear();
    final EmbeddedChannel plain = channel(0L);
    final EmbeddedChannel first = channel(1L << 20);
    final EmbeddedChannel second = channel(1L << 20);
    final byte[] expected = wire(plain, packet(1));

    assertArrayEquals(expected, wire(first, packet(1)));
    assertEquals(0, CompressedFrames.entries());
    assertArrayEquals(expected, wire(second, packet(1)));
    assertEquals(1, CompressedFrames.entries());
    assertArrayEquals(expected, wire(first, packet(1)));
    assertEquals(1L, CompressedFrames.reused());

    assertArrayEquals(wire(plain, packet(2)), wire(first, packet(2)));
    assertEquals(1L, CompressedFrames.reused());

    plain.finishAndReleaseAll();
    first.finishAndReleaseAll();
    second.finishAndReleaseAll();
    CompressedFrames.clear();
  }

  @Test
  void storeStaysUnderItsLimit() {
    CompressedFrames.clear();
    final EmbeddedChannel channel = channel(64L << 10);
    for (int round = 0; round < 2; round++) {
      for (int seed = 0; seed < 17; seed++) {
        wire(channel, packet(seed));
      }
    }
    channel.finishAndReleaseAll();
    assertEquals(true, CompressedFrames.held() <= 64L << 10);
    CompressedFrames.clear();
  }
}
