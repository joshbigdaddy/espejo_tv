import com.espejotv.mirror.Protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;

public class ProtocolTest {
    public static void main(String[] args) throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(raw);
        Protocol.writeHeader(out, 1080, 1920, 30, 14_000_000);
        byte[] frame = new byte[] {0, 0, 0, 1, 103, 1, 2, 3};
        Protocol.writeFrame(out, frame, Protocol.FLAG_KEY | Protocol.FLAG_CONFIG, 1234L);
        Protocol.writeFrame(out, new byte[] {9, 9}, Protocol.FLAG_KEY, 2000L);

        DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw.toByteArray()));
        Protocol.Header header = Protocol.readHeader(in);
        if (header.width != 1080 || header.height != 1920 || header.fps != 30 || header.bitrate != 14_000_000) {
            throw new RuntimeException("header");
        }
        Protocol.Frame first = Protocol.readFrame(in);
        if (first.data.length != 8 || first.flags != (Protocol.FLAG_KEY | Protocol.FLAG_CONFIG) || first.pts != 1234L) {
            throw new RuntimeException("frame1");
        }
        Protocol.Frame second = Protocol.readFrame(in);
        if (second.data.length != 2 || second.data[0] != 9) throw new RuntimeException("frame2");
        byte[] csd = Protocol.extractCsd(new byte[] {
                0, 0, 0, 1, 103, 10, 11,
                0, 0, 0, 1, 104, 20,
                0, 0, 0, 1, 101, 30, 31
        });
        if (csd == null || csd.length < 8) throw new RuntimeException("csd " + (csd == null ? -1 : csd.length));
        System.out.println("protocol ok");
    }
}
