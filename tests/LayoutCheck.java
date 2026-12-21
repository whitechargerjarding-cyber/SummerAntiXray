package town.summer.sax;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

final class LayoutCheck {
    private static void reject(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("accepted malformed section");
    }

    public static void main(String[] args) {
        int protocol = Integer.getInteger("test.protocol");
        ByteBuffer data = ByteBuffer.allocate(8);
        ChunkLayout.skipCounters(data);
        assert data.position() == (protocol < 775 ? 2 : 4);
        ChunkLayout.checkTail(ByteBuffer.allocate(0));
        reject(() -> ChunkLayout.checkTail(ByteBuffer.wrap(new byte[] {0, 1})));
        Runnable padding = () -> ChunkLayout.checkTail(ByteBuffer.allocate(2));
        if (protocol == 770) padding.run();
        else reject(padding);

        for (int words : new int[] {0, 1, 256, 512}) {
            var encoded = new ByteArrayOutputStream();
            ChunkLayout.writeLength(encoded, words);
            var in = ByteBuffer.wrap(encoded.toByteArray());
            if (protocol < 770) {
                assert Column.read(in) == words;
                in.rewind();
                reject(() -> ChunkLayout.checkLength(in, words + 1));
                in.rewind();
            } else assert encoded.size() == 0;
            ChunkLayout.checkLength(in, words);
            assert !in.hasRemaining();
        }
        System.out.println("PASS protocol " + protocol);
    }
}
