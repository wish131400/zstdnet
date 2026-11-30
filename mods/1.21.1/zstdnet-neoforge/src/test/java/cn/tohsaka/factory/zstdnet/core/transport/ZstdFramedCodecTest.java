package cn.tohsaka.factory.zstdnet.core.transport;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import net.minecraft.network.CipherDecoder;
import net.minecraft.network.CipherEncoder;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.Varint21FrameDecoder;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.PacketFlow;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdFramedCodecTest {
    @Test
    void encryptedTransportDeliversOversizedSyncPacketsInOrder() throws Exception {
        EmbeddedChannel sender = new EmbeddedChannel();
        EmbeddedChannel receiver = new EmbeddedChannel();
        ByteBuf wire = Unpooled.buffer();
        try {
            sender.pipeline().addLast("encrypt", new CipherEncoder(cipher(Cipher.ENCRYPT_MODE)));
            sender.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
            sender.pipeline().addLast("compress", new CompressionEncoder(256));
            receiver.pipeline().addLast("decrypt", new CipherDecoder(cipher(Cipher.DECRYPT_MODE)));
            receiver.pipeline().addLast("splitter", new Varint21FrameDecoder(null));
            receiver.pipeline().addLast("decompress", new CompressionDecoder(256, true));
            Connection outgoing = connection(sender);
            Connection incoming = connection(receiver);
            ZstdPipeline.enableExtendedPacketLengths(outgoing);
            ZstdPipeline.enableExtendedPacketLengths(incoming);
            ZstdPipeline.installClientDecoder(incoming, () -> { });
            receiver.runPendingTasks();

            byte[] activation = {1, 2, 3};
            sender.writeOutbound(Unpooled.wrappedBuffer(activation));
            appendOutbound(sender, wire);
            ZstdPipeline.installClientEncoder(outgoing, 3);
            sender.runPendingTasks();

            byte[][] packets = {
                activation, {4}, new byte[5_365_775], new byte[8_388_603], {5}
            };
            Random data = new Random(14);
            for (int index = 1; index < packets.length; index++) {
                if (packets[index].length > 1) {
                    data.nextBytes(packets[index]);
                }
                sender.writeOutbound(Unpooled.wrappedBuffer(packets[index]));
                flushBatches(sender);
                appendOutbound(sender, wire);
            }

            // Exercise a fragmented socket read and several coalesced frames in the next read.
            receiver.writeInbound(wire.readRetainedSlice(2));
            assertNull(receiver.readInbound());
            receiver.writeInbound(wire.retain());
            for (byte[] packet : packets) {
                ByteBuf restored = receiver.readInbound();
                assertNotNull(restored);
                try {
                    assertArrayEquals(packet, ByteBufUtil.getBytes(restored));
                } finally {
                    restored.release();
                }
            }
            assertNull(receiver.readInbound());
            assertNull(receiver.pipeline().get("decompress"));
        } finally {
            wire.release();
            sender.finishAndReleaseAll();
            receiver.finishAndReleaseAll();
        }
    }

    @Test
    void rejectsOversizedOutgoingPacketBeyondZstdLimit() throws Exception {
        EmbeddedChannel sender = new EmbeddedChannel();
        try {
            sender.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
            Connection connection = connection(sender);
            ZstdPipeline.enableExtendedPacketLengths(connection);
            ZstdPipeline.installClientEncoder(connection, 3);
            sender.runPendingTasks();

            ByteBuf packet = Unpooled.buffer(8 * 1024 * 1024 + 1).writeZero(8 * 1024 * 1024 + 1);
            EncoderException failure = assertThrows(EncoderException.class, () -> sender.writeOutbound(packet));
            assertTrue(failure.getMessage().contains("exceeds Zstd size limit"));
            assertEquals(0, packet.refCnt());
            assertNull(sender.readOutbound());
        } finally {
            sender.finishAndReleaseAll();
        }
    }

    @Test
    void acceptsFragmentedVanillaFrameWithFourByteLength() {
        EmbeddedChannel decoder = new EmbeddedChannel(new ZstdFramedCodec.Decoder(ignored -> { }, ignored -> { }));
        int payloadLength = 2 * 1024 * 1024;
        ByteBuf frame = Unpooled.buffer(payloadLength + 4)
            .writeByte(0x80).writeByte(0x80).writeByte(0x80).writeByte(1).writeZero(payloadLength);
        decoder.writeInbound(frame.readRetainedSlice(3));
        assertNull(decoder.readInbound());
        decoder.writeInbound(frame.readRetainedSlice(1));
        assertNull(decoder.readInbound());
        assertTrue(decoder.writeInbound(frame));
        ByteBuf restored = decoder.readInbound();
        assertEquals(payloadLength + 4, restored.readableBytes());
        assertEquals(0x80808001, restored.readInt());
        restored.release();
        decoder.finishAndReleaseAll();
    }

    @Test
    void rejectsOversizedVanillaLengthBeforeWaitingForPayload() {
        EmbeddedChannel decoder = new EmbeddedChannel(new ZstdFramedCodec.Decoder(ignored -> { }, ignored -> { }));
        ByteBuf bad = Unpooled.buffer(5)
            .writeByte(0xFF).writeByte(0xFF).writeByte(0xFF).writeByte(0xFF).writeByte(7);
        assertThrows(DecoderException.class, () -> decoder.writeInbound(bad));
        decoder.pipeline().remove(ZstdFramedCodec.Decoder.class);
        decoder.finishAndReleaseAll();
    }

    @Test
    void compressesRepeatedFramesAcrossOneConnection() {
        EmbeddedChannel encoder = new EmbeddedChannel(new ZstdFramedCodec.Encoder(3, ignored -> { }, ignored -> { }));
        EmbeddedChannel decoder = new EmbeddedChannel(new ZstdFramedCodec.Decoder(ignored -> { }, ignored -> { }));
        byte[] raw = new byte[64 * 1024];
        Arrays.fill(raw, (byte) 'a');
        for (int count = 0; count < 3; count++) {
            assertTrue(encoder.writeOutbound(Unpooled.wrappedBuffer(raw)));
            ByteBuf compressed = encoder.readOutbound();
            assertTrue(compressed.readableBytes() < raw.length / 10);
            assertTrue(decoder.writeInbound(compressed));
            ByteBuf restored = decoder.readInbound();
            byte[] actual = new byte[restored.readableBytes()];
            restored.readBytes(actual);
            assertArrayEquals(raw, actual);
            restored.release();
        }
        encoder.finishAndReleaseAll();
        decoder.finishAndReleaseAll();
    }

    @Test
    void acceptsQueuedVanillaFrameAndFragmentedZstdFrame() {
        EmbeddedChannel encoder = new EmbeddedChannel(new ZstdFramedCodec.Encoder(3, ignored -> { }, ignored -> { }));
        EmbeddedChannel decoder = new EmbeddedChannel(new ZstdFramedCodec.Decoder(ignored -> { }, ignored -> { }));
        byte[] vanilla = {3, 1, 2, 3};
        assertTrue(decoder.writeInbound(Unpooled.wrappedBuffer(vanilla)));
        ByteBuf oldFrame = decoder.readInbound();
        assertEquals(4, oldFrame.readableBytes());
        oldFrame.release();

        byte[] raw = new byte[4096];
        Arrays.fill(raw, (byte) 42);
        encoder.writeOutbound(Unpooled.wrappedBuffer(raw));
        flushBatches(encoder);
        ByteBuf compressed = encoder.readOutbound();
        byte[] wire = new byte[compressed.readableBytes()];
        compressed.readBytes(wire);
        compressed.release();
        for (byte b : wire) {
            decoder.writeInbound(Unpooled.wrappedBuffer(new byte[] {b}));
        }
        ByteBuf restored = decoder.readInbound();
        byte[] actual = new byte[restored.readableBytes()];
        restored.readBytes(actual);
        assertArrayEquals(raw, actual);
        restored.release();
        encoder.finishAndReleaseAll();
        decoder.finishAndReleaseAll();
    }

    @Test
    void rejectsOversizedFrameBeforeAllocatingPayload() {
        EmbeddedChannel decoder = new EmbeddedChannel(new ZstdFramedCodec.Decoder(ignored -> { }, ignored -> { }));
        ByteBuf bad = Unpooled.buffer(12).writeInt(0x80808080).writeInt(Integer.MAX_VALUE).writeInt(1);
        assertThrows(DecoderException.class, () -> decoder.writeInbound(bad));
        decoder.pipeline().remove(ZstdFramedCodec.Decoder.class);
        decoder.finishAndReleaseAll();
    }

    @Test
    void acceptsCoalescedVanillaAndZstdFramesAndSwitchesInboundOnce() {
        EmbeddedChannel encoder = new EmbeddedChannel(new ZstdFramedCodec.Encoder(3, ignored -> { }, ignored -> { }));
        AtomicInteger switches = new AtomicInteger();
        EmbeddedChannel decoder = new EmbeddedChannel(new ZstdFramedCodec.Decoder(
            ignored -> { }, ignored -> { }, switches::incrementAndGet));
        byte[] raw = new byte[2048];
        Arrays.fill(raw, (byte) 7);
        ByteBuf combined = Unpooled.buffer();
        combined.writeBytes(new byte[] {2, 0, 1});
        for (int index = 0; index < 2; index++) {
            encoder.writeOutbound(Unpooled.wrappedBuffer(raw));
            flushBatches(encoder);
            ByteBuf compressed = encoder.readOutbound();
            combined.writeBytes(compressed);
            compressed.release();
        }

        assertTrue(decoder.writeInbound(combined));
        ByteBuf vanilla = decoder.readInbound();
        assertEquals(3, vanilla.readableBytes());
        vanilla.release();
        for (int index = 0; index < 2; index++) {
            ByteBuf restored = decoder.readInbound();
            byte[] actual = new byte[restored.readableBytes()];
            restored.readBytes(actual);
            assertArrayEquals(raw, actual);
            restored.release();
        }
        assertEquals(1, switches.get());
        encoder.finishAndReleaseAll();
        decoder.finishAndReleaseAll();
    }

    @Test
    void rejectsCorruptZstdPayload() {
        EmbeddedChannel decoder = new EmbeddedChannel(new ZstdFramedCodec.Decoder(ignored -> { }, ignored -> { }));
        ByteBuf bad = Unpooled.buffer(16).writeInt(0x80808080).writeInt(100).writeInt(4).writeInt(0);
        assertThrows(DecoderException.class, () -> decoder.writeInbound(bad));
        decoder.pipeline().remove(ZstdFramedCodec.Decoder.class);
        decoder.finishAndReleaseAll();
    }

    @Test
    void deliversQueuedVanillaFrameBeforeRemovingVanillaDecompressor() {
        EmbeddedChannel encoder = new EmbeddedChannel(new ZstdFramedCodec.Encoder(3, ignored -> { }, ignored -> { }));
        AtomicInteger vanillaFrames = new AtomicInteger();
        EmbeddedChannel[] channels = new EmbeddedChannel[1];
        EmbeddedChannel decoder = new EmbeddedChannel();
        channels[0] = decoder;
        decoder.pipeline().addLast("zstd", new ZstdFramedCodec.Decoder(ignored -> { }, ignored -> { },
            () -> channels[0].pipeline().remove("decompress")));
        decoder.pipeline().addLast("decompress", new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext context, Object message) {
                    vanillaFrames.incrementAndGet();
                    context.fireChannelRead(message);
                }
            });
        encoder.writeOutbound(Unpooled.wrappedBuffer(new byte[] {2, 8, 9}));
        flushBatches(encoder);
        ByteBuf zstd = encoder.readOutbound();
        ByteBuf combined = Unpooled.buffer().writeBytes(new byte[] {2, 0, 1}).writeBytes(zstd);
        zstd.release();

        assertTrue(decoder.writeInbound(combined));
        assertEquals(1, vanillaFrames.get());
        assertNull(decoder.pipeline().get("decompress"));
        ((ByteBuf) decoder.readInbound()).release();
        ((ByteBuf) decoder.readInbound()).release();
        encoder.finishAndReleaseAll();
        decoder.finishAndReleaseAll();
    }

    private static void appendOutbound(EmbeddedChannel sender, ByteBuf wire) {
        ByteBuf frame;
        while ((frame = sender.readOutbound()) != null) {
            try {
                wire.writeBytes(frame);
            } finally {
                frame.release();
            }
        }
    }

    private static Connection connection(Channel channel) throws ReflectiveOperationException {
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        Field field = Connection.class.getDeclaredField("channel");
        field.setAccessible(true);
        field.set(connection, channel);
        return connection;
    }

    private static Cipher cipher(int mode) throws Exception {
        byte[] key = new byte[16];
        Cipher cipher = Cipher.getInstance("AES/CFB8/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
        return cipher;
    }

    private static void flushBatches(EmbeddedChannel channel) {
        channel.advanceTimeBy(2, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        channel.checkException();
    }
}
