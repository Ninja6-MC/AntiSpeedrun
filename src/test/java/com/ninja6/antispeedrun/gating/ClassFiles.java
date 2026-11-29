package com.ninja6.antispeedrun.gating;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * A very small class-file reader: the constant pool and one method's code array, which is what the
 * structural no-allocation checks on the lookup classes need and nothing more.
 */
final class ClassFiles {

    private ClassFiles() {
    }

    /** Every UTF-8 entry in a compiled class's constant pool: class names, descriptors, literals. */
    static List<String> constantPoolText(Class<?> type) throws IOException {
        return new ArrayList<>(readConstantPool(open(type), type.getSimpleName()).values());
    }

    /** The code array of the named method, which must appear exactly once in {@code type}. */
    static byte[] bytecodeOf(Class<?> type, String methodName) throws IOException {
        String name = type.getSimpleName();
        DataInputStream data = open(type);
        Map<Integer, String> pool = readConstantPool(data, name);

        data.skipBytes(2 + 2 + 2);                          // access flags, this class, super class
        data.skipBytes(2 * data.readUnsignedShort());       // interfaces
        skipMembers(data, pool);                            // fields

        int methods = data.readUnsignedShort();
        byte[] found = null;
        for (int i = 0; i < methods; i++) {
            data.skipBytes(2);                              // access flags
            String memberName = pool.get(data.readUnsignedShort());
            data.skipBytes(2);                              // descriptor
            byte[] code = readCodeAttribute(data, pool);
            if (methodName.equals(memberName) && code != null) {
                assertNotNull(memberName);
                found = code;
            }
        }
        assertNotNull(found, "no Code attribute for " + name + "#" + methodName);
        return found;
    }

    private static DataInputStream open(Class<?> type) throws IOException {
        String resource = type.getSimpleName() + ".class";
        try (InputStream in = type.getResourceAsStream(resource)) {
            assertNotNull(in, "could not read the compiled " + resource);
            return new DataInputStream(new ByteArrayInputStream(in.readAllBytes()));
        }
    }

    /** Reads the header and constant pool, leaving the stream positioned on the access flags. */
    private static Map<Integer, String> readConstantPool(DataInputStream data, String name)
            throws IOException {
        assertEquals(0xCAFEBABE, data.readInt(), name + " is not a class file");
        data.readUnsignedShort();  // minor version
        data.readUnsignedShort();  // major version

        int count = data.readUnsignedShort();
        Map<Integer, String> utf8 = new HashMap<>();
        for (int i = 1; i < count; i++) {
            int tag = data.readUnsignedByte();
            switch (tag) {
                case 1 -> utf8.put(i, data.readUTF());
                case 7, 8, 16, 19, 20 -> data.skipBytes(2);
                case 15 -> data.skipBytes(3);
                case 3, 4, 9, 10, 11, 12, 17, 18 -> data.skipBytes(4);
                case 5, 6 -> {
                    data.skipBytes(8);
                    i++;  // longs and doubles occupy two constant-pool slots
                }
                default -> throw new IOException("unknown constant pool tag " + tag + " at index "
                        + i + " in " + name);
            }
        }
        return utf8;
    }

    /** Skips a whole {@code field_info} table. */
    private static void skipMembers(DataInputStream data, Map<Integer, String> pool)
            throws IOException {
        int members = data.readUnsignedShort();
        for (int i = 0; i < members; i++) {
            data.skipBytes(2 + 2 + 2);  // access flags, name, descriptor
            readCodeAttribute(data, pool);
        }
    }

    /**
     * Walks one attribute table, returning the code array of its {@code Code} attribute if it has
     * one. Every other attribute is skipped by its declared length, so unknown attributes are
     * harmless.
     */
    private static byte[] readCodeAttribute(DataInputStream data, Map<Integer, String> pool)
            throws IOException {
        int attributes = data.readUnsignedShort();
        byte[] code = null;
        for (int i = 0; i < attributes; i++) {
            String attribute = pool.get(data.readUnsignedShort());
            int length = data.readInt();
            if (!"Code".equals(attribute)) {
                data.skipBytes(length);
                continue;
            }
            data.skipBytes(2 + 2);  // max stack, max locals
            int codeLength = data.readInt();
            code = new byte[codeLength];
            data.readFully(code);
            data.skipBytes(length - 8 - codeLength);  // exception table and nested attributes
        }
        return code;
    }
}
