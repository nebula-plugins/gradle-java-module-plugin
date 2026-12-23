/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.BitSet;
import java.util.Set;
import java.util.TreeSet;

/**
 * Reads the class names a class file links against from its constant pool.
 *
 * <p>The worker compiles for Java 9, so neither {@code java.lang.classfile} nor a bundled bytecode library is available.
 * Class entries cover instantiation, calls, field access, casts and supertypes. Descriptors and signatures cover types
 * that only appear in member declarations, method references and annotations. String literals are skipped.
 */
final class ClassReferences {
    private static final int UTF8 = 1;
    private static final int INTEGER = 3;
    private static final int FLOAT = 4;
    private static final int LONG = 5;
    private static final int DOUBLE = 6;
    private static final int CLASS = 7;
    private static final int STRING = 8;
    private static final int FIELD_REF = 9;
    private static final int METHOD_REF = 10;
    private static final int INTERFACE_METHOD_REF = 11;
    private static final int NAME_AND_TYPE = 12;
    private static final int METHOD_HANDLE = 15;
    private static final int METHOD_TYPE = 16;
    private static final int DYNAMIC = 17;
    private static final int INVOKE_DYNAMIC = 18;
    private static final int MODULE = 19;
    private static final int PACKAGE = 20;

    private ClassReferences() {
    }

    /**
     * Returns internal names, such as {@code java/util/List}, of the classes referenced by a class file.
     */
    static Set<String> read(InputStream classFile) throws IOException {
        DataInputStream input = new DataInputStream(classFile);
        if (input.readInt() != 0xCAFEBABE) {
            throw new IOException("Not a class file");
        }
        input.readUnsignedShort();
        input.readUnsignedShort();
        int count = input.readUnsignedShort();
        String[] utf8 = new String[count];
        BitSet classNames = new BitSet(count);
        BitSet literals = new BitSet(count);
        for (int index = 1; index < count; index++) {
            int tag = input.readUnsignedByte();
            switch (tag) {
                case UTF8:
                    utf8[index] = input.readUTF();
                    break;
                case CLASS:
                    classNames.set(input.readUnsignedShort());
                    break;
                case STRING:
                    literals.set(input.readUnsignedShort());
                    break;
                case METHOD_TYPE:
                case MODULE:
                case PACKAGE:
                    input.readUnsignedShort();
                    break;
                case METHOD_HANDLE:
                    input.skipBytes(3);
                    break;
                case INTEGER:
                case FLOAT:
                case FIELD_REF:
                case METHOD_REF:
                case INTERFACE_METHOD_REF:
                case NAME_AND_TYPE:
                case DYNAMIC:
                case INVOKE_DYNAMIC:
                    input.skipBytes(4);
                    break;
                case LONG:
                case DOUBLE:
                    input.skipBytes(8);
                    index++;
                    break;
                default:
                    throw new IOException("Unknown constant pool tag " + tag + " at index " + index);
            }
        }
        Set<String> references = new TreeSet<>();
        for (int index = 1; index < count; index++) {
            String value = utf8[index];
            if (value == null || literals.get(index) && !classNames.get(index)) {
                continue;
            }
            if (classNames.get(index) && !value.startsWith("[")) {
                references.add(value);
            } else {
                descriptorTypes(value, references);
            }
        }
        return references;
    }

    // Collects class names from field, method and generic signature syntax. Member names cannot contain ';'.
    private static void descriptorTypes(String value, Set<String> references) {
        if (value.indexOf(';') < 0) {
            return;
        }
        int length = value.length();
        int index = 0;
        while (index < length) {
            char character = value.charAt(index);
            if (character == 'T') {
                // Type variable: TName;
                int end = value.indexOf(';', index);
                index = end < 0 ? length : end + 1;
            } else if (character == '.') {
                // Inner class suffix in a generic signature: Outer<...>.Inner; shares the outer class's package.
                index++;
                while (index < length && "<;".indexOf(value.charAt(index)) < 0) {
                    index++;
                }
            } else if (character == 'L') {
                int end = index + 1;
                while (end < length && "<;.:[()".indexOf(value.charAt(end)) < 0) {
                    end++;
                }
                if (end < length && end > index + 1 && (value.charAt(end) == ';' || value.charAt(end) == '<')) {
                    references.add(value.substring(index + 1, end));
                }
                index = end;
            } else {
                index++;
            }
        }
    }
}
