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

package com.velocitypowered.proxy.network;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.ProtocolDetectionState;
import io.netty.handler.codec.haproxy.HAProxyMessageDecoder;
import io.netty.util.AttributeKey;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Accepts a PROXY protocol header only from trusted source addresses and lets every other
 * connection through untouched.
 */
public final class OptionalProxyProtocolDecoder extends ByteToMessageDecoder {

  public static final AttributeKey<Boolean> PROXIED = AttributeKey.valueOf("apiary-proxied");

  private static final Logger LOGGER = LogManager.getLogger(OptionalProxyProtocolDecoder.class);
  private static final byte[] V1 = "PROXY ".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] V2 = {0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A};
  private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

  private final List<Cidr> trusted;
  private final boolean required;
  private final List<String> bypassHandlers;

  public OptionalProxyProtocolDecoder(final List<Cidr> trusted, final boolean required,
      final List<String> bypassHandlers) {
    this.trusted = trusted;
    this.required = required;
    this.bypassHandlers = bypassHandlers;
  }

  private void pass(final ChannelHandlerContext ctx, final ByteBuf in) {
    if (required) {
      in.skipBytes(in.readableBytes());
      ctx.close();
    } else {
      ctx.pipeline().remove(this);
    }
  }

  @Override
  protected void decode(final ChannelHandlerContext ctx, final ByteBuf in, final List<Object> out) {
    if (!prefixOf(in, V1) && !prefixOf(in, V2)) {
      pass(ctx, in);
      return;
    }
    final ProtocolDetectionState state = HAProxyMessageDecoder.detectProtocol(in).state();
    if (state == ProtocolDetectionState.NEEDS_MORE_DATA) {
      return;
    }
    if (state == ProtocolDetectionState.INVALID) {
      pass(ctx, in);
      return;
    }
    final SocketAddress source = ctx.channel().remoteAddress();
    final InetAddress address = source instanceof InetSocketAddress inet ? inet.getAddress() : null;
    final boolean allowed = address != null && trusted.stream().anyMatch(cidr -> cidr.contains(address));
    if (address != null && REPORTED.add(address.getHostAddress())) {
      LOGGER.info("PROXY protocol header from {} ({})", address.getHostAddress(), allowed ? "trusted" : "rejected");
    }
    if (!allowed) {
      in.skipBytes(in.readableBytes());
      ctx.close();
      return;
    }
    ctx.channel().attr(PROXIED).set(true);
    for (final String name : bypassHandlers) {
      if (ctx.pipeline().get(name) != null) {
        ctx.pipeline().remove(name);
      }
    }
    ctx.pipeline().replace(this, "haproxy-decoder", new HAProxyMessageDecoder());
  }

  private static boolean prefixOf(final ByteBuf in, final byte[] signature) {
    final int length = Math.min(in.readableBytes(), signature.length);
    for (int i = 0; i < length; i++) {
      if (in.getByte(in.readerIndex() + i) != signature[i]) {
        return false;
      }
    }
    return true;
  }

  /**
   * An address range written as {@code address/prefix} or a single address.
   */
  public record Cidr(byte[] network, int prefix) {

    /**
     * Parses an address range.
     *
     * @param text the range, such as {@code 10.0.0.0/8} or {@code 1.2.3.4}
     * @return the parsed range
     */
    public static Cidr parse(final String text) {
      final String trimmed = text.trim();
      final int slash = trimmed.indexOf('/');
      try {
        final byte[] network = InetAddress.getByName(slash < 0 ? trimmed : trimmed.substring(0, slash)).getAddress();
        final int prefix = slash < 0 ? network.length * 8 : Integer.parseInt(trimmed.substring(slash + 1));
        return new Cidr(network, prefix);
      } catch (final Exception e) {
        throw new IllegalArgumentException("Invalid address range: " + text, e);
      }
    }

    /**
     * Whether the address falls inside this range.
     *
     * @param address the address to test
     * @return true when the address is inside the range
     */
    public boolean contains(final InetAddress address) {
      final byte[] bytes = address.getAddress();
      if (bytes.length != network.length) {
        return false;
      }
      int bits = prefix;
      for (int i = 0; i < bytes.length && bits > 0; i++) {
        final int mask = bits >= 8 ? 0xFF : (0xFF << (8 - bits)) & 0xFF;
        if ((bytes[i] & mask) != (network[i] & mask)) {
          return false;
        }
        bits -= 8;
      }
      return true;
    }
  }
}
