import dev.spectralgi.NativeBridge;
public final class CompileStats {
    public static void main(String[] a) {
        NativeBridge.load();
        try {
            java.nio.ByteBuffer atlas=java.nio.ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.nativeOrder()); atlas.putInt(-1).flip();
            NativeBridge.atlas(1,1,atlas);
        } finally { NativeBridge.close(); }
    }
}
