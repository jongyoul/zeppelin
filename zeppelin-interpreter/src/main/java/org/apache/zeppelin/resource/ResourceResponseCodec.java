/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.zeppelin.resource;

import org.apache.zeppelin.tabledata.ColumnDef;
import org.apache.zeppelin.tabledata.Row;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;

/** Explicit, hook-free wire encoding for remote resource response values. */
final class ResourceResponseCodec {
  private static final int MAGIC = 0x5a525231; // ZRR1
  private static final int MAX_DEPTH = 32;
  private static final int MAX_VALUES = 100_000;
  private static final int MAX_ARRAY_ELEMENTS = 50_000;
  private static final int MAX_STRING_BYTES = 4 * 1024 * 1024;

  private static final int NULL = 0;
  private static final int STRING = 1;
  private static final int BOOLEAN = 2;
  private static final int CHARACTER = 3;
  private static final int BYTE = 4;
  private static final int SHORT = 5;
  private static final int INTEGER = 6;
  private static final int LONG = 7;
  private static final int FLOAT = 8;
  private static final int DOUBLE = 9;
  private static final int COLUMN_TYPE = 10;
  private static final int ARRAY = 11;
  private static final int RESOURCE_ID = 12;
  private static final int RESOURCE = 13;
  private static final int COLUMN_DEF = 14;
  private static final int ROW = 15;
  private static final int LIST = 16;

  private ResourceResponseCodec() {
  }

  static ByteBuffer encode(Object value) throws IOException {
    BoundedOutputStream bounded = new BoundedOutputStream(ResourceResponseLimits.MAX_MESSAGE_BYTES);
    try (DataOutputStream output = new DataOutputStream(bounded)) {
      output.writeInt(MAGIC);
      new Encoder(output).writeValue(value, 0);
    }
    return ByteBuffer.wrap(bounded.toByteArray());
  }

  static boolean isExplicitFormat(ByteBuffer response) {
    return response != null && response.remaining() >= Integer.BYTES
        && response.getInt(response.position()) == MAGIC;
  }

  static Object decode(ByteBuffer response) throws IOException {
    if (response == null || response.remaining() > ResourceResponseLimits.MAX_MESSAGE_BYTES) {
      throw new IOException("Remote resource response exceeds the byte limit");
    }
    ByteBuffer source = response.duplicate();
    try (DataInputStream input = new DataInputStream(new ByteBufferInputStream(source))) {
      if (input.readInt() != MAGIC) {
        throw new IOException("Remote resource response has an unknown format");
      }
      Object value = new Decoder(input, source).readValue(0);
      if (source.hasRemaining()) {
        throw new IOException("Remote resource response contains trailing data");
      }
      return value;
    } catch (EOFException e) {
      throw new IOException("Remote resource response is truncated", e);
    }
  }

  private static final class Encoder {
    private final DataOutputStream output;
    private final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private int values;
    private int arrayElements;
    private int stringBytes;

    private Encoder(DataOutputStream output) {
      this.output = output;
    }

    private void writeValue(Object value, int depth) throws IOException {
      requireDepth(depth);
      if (++values > MAX_VALUES) {
        throw new IOException("Remote resource response exceeds the value limit");
      }
      if (value == null) {
        output.writeByte(NULL);
        return;
      }
      Class<?> type = value.getClass();
      if (type == String.class) {
        output.writeByte(STRING);
        writeString((String) value);
      } else if (type == Boolean.class) {
        output.writeByte(BOOLEAN);
        output.writeBoolean((Boolean) value);
      } else if (type == Character.class) {
        output.writeByte(CHARACTER);
        output.writeChar((Character) value);
      } else if (type == Byte.class) {
        output.writeByte(BYTE);
        output.writeByte((Byte) value);
      } else if (type == Short.class) {
        output.writeByte(SHORT);
        output.writeShort((Short) value);
      } else if (type == Integer.class) {
        output.writeByte(INTEGER);
        output.writeInt((Integer) value);
      } else if (type == Long.class) {
        output.writeByte(LONG);
        output.writeLong((Long) value);
      } else if (type == Float.class) {
        output.writeByte(FLOAT);
        output.writeFloat((Float) value);
      } else if (type == Double.class) {
        output.writeByte(DOUBLE);
        output.writeDouble((Double) value);
      } else if (type == ColumnDef.TYPE.class) {
        output.writeByte(COLUMN_TYPE);
        output.writeByte(((ColumnDef.TYPE) value).ordinal());
      } else if (type.isArray()) {
        markComposite(value);
        output.writeByte(ARRAY);
        writeType(type.getComponentType(), depth + 1);
        int length = Array.getLength(value);
        reserveArray(length);
        output.writeInt(length);
        if (type.getComponentType().isPrimitive()) {
          writePrimitiveArray(value, type.getComponentType(), length);
        } else {
          for (int index = 0; index < length; index++) {
            writeValue(Array.get(value, index), depth + 1);
          }
        }
      } else if (type == ResourceId.class) {
        markComposite(value);
        ResourceId id = (ResourceId) value;
        require(id.getResourcePoolId(), "resource pool id");
        require(id.getName(), "resource name");
        output.writeByte(RESOURCE_ID);
        writeNullableString(id.getResourcePoolId());
        writeNullableString(id.getNoteId());
        writeNullableString(id.getParagraphId());
        writeNullableString(id.getName());
      } else if (type == Resource.class) {
        markComposite(value);
        Resource resource = (Resource) value;
        require(resource.getResourceId(), "resource id");
        require(resource.getClassName(), "resource class name");
        output.writeByte(RESOURCE);
        writeValue(resource.getResourceId(), depth + 1);
        output.writeBoolean(resource.isSerializable());
        writeNullableString(resource.getClassName());
      } else if (type == ColumnDef.class) {
        markComposite(value);
        ColumnDef column = (ColumnDef) value;
        require(column.name(), "column name");
        require(column.type(), "column type");
        output.writeByte(COLUMN_DEF);
        writeNullableString(column.name());
        output.writeByte(column.type().ordinal());
      } else if (type == Row.class) {
        markComposite(value);
        Row row = (Row) value;
        require(row.get(), "row data");
        output.writeByte(ROW);
        writeValue(row.get(), depth + 1);
      } else if (type == ArrayList.class || type == LinkedList.class) {
        markComposite(value);
        List<?> list = (List<?>) value;
        reserveArray(list.size());
        output.writeByte(LIST);
        output.writeInt(list.size());
        for (Object element : list) {
          writeValue(element, depth + 1);
        }
      } else {
        throw new IOException("Unsupported remote resource value: " + type.getName());
      }
    }

    private void writeType(Class<?> type, int depth) throws IOException {
      requireDepth(depth);
      if (type.isArray()) {
        output.writeByte(ARRAY);
        writeType(type.getComponentType(), depth + 1);
        return;
      }
      int tag = tagForType(type);
      if (tag < 0) {
        throw new IOException("Unsupported remote resource array type: " + type.getName());
      }
      output.writeByte(tag);
      output.writeBoolean(type.isPrimitive());
    }

    private void writePrimitiveArray(Object value, Class<?> component, int length)
        throws IOException {
      for (int index = 0; index < length; index++) {
        if (component == boolean.class) {
          output.writeBoolean(Array.getBoolean(value, index));
        } else if (component == char.class) {
          output.writeChar(Array.getChar(value, index));
        } else if (component == byte.class) {
          output.writeByte(Array.getByte(value, index));
        } else if (component == short.class) {
          output.writeShort(Array.getShort(value, index));
        } else if (component == int.class) {
          output.writeInt(Array.getInt(value, index));
        } else if (component == long.class) {
          output.writeLong(Array.getLong(value, index));
        } else if (component == float.class) {
          output.writeFloat(Array.getFloat(value, index));
        } else if (component == double.class) {
          output.writeDouble(Array.getDouble(value, index));
        } else {
          throw new IOException("Unsupported primitive array type");
        }
      }
    }

    private void writeNullableString(String value) throws IOException {
      output.writeBoolean(value != null);
      if (value != null) {
        writeString(value);
      }
    }

    private void writeString(String value) throws IOException {
      byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
      stringBytes = addWithinLimit(stringBytes, bytes.length, MAX_STRING_BYTES, "string byte");
      output.writeInt(bytes.length);
      output.write(bytes);
    }

    private void markComposite(Object value) throws IOException {
      if (!seen.add(value)) {
        throw new IOException("Remote resource response contains a cycle or alias");
      }
    }

    private void reserveArray(int length) throws IOException {
      if (length < 0) {
        throw new IOException("Negative remote resource array length");
      }
      arrayElements = addWithinLimit(
          arrayElements, length, MAX_ARRAY_ELEMENTS, "array element");
    }
  }

  private static final class Decoder {
    private final DataInputStream input;
    private final ByteBuffer source;
    private int values;
    private int arrayElements;
    private int stringBytes;

    private Decoder(DataInputStream input, ByteBuffer source) {
      this.input = input;
      this.source = source;
    }

    private Object readValue(int depth) throws IOException {
      requireDepth(depth);
      if (++values > MAX_VALUES) {
        throw new IOException("Remote resource response exceeds the value limit");
      }
      int tag = input.readUnsignedByte();
      switch (tag) {
        case NULL:
          return null;
        case STRING:
          return readString();
        case BOOLEAN:
          return input.readBoolean();
        case CHARACTER:
          return input.readChar();
        case BYTE:
          return input.readByte();
        case SHORT:
          return input.readShort();
        case INTEGER:
          return input.readInt();
        case LONG:
          return input.readLong();
        case FLOAT:
          return input.readFloat();
        case DOUBLE:
          return input.readDouble();
        case COLUMN_TYPE:
          return readColumnType();
        case ARRAY:
          return readArray(depth + 1);
        case RESOURCE_ID:
          return readResourceId();
        case RESOURCE:
          return readResource(depth + 1);
        case COLUMN_DEF:
          return new ColumnDef(require(readNullableString(), "column name"), readColumnType());
        case ROW:
          Object row = readValue(depth + 1);
          if (!(row instanceof Object[])) {
            throw new IOException("Remote row data is not an object array");
          }
          return new Row((Object[]) row);
        case LIST:
          return readList(depth + 1);
        default:
          throw new IOException("Unknown remote resource value tag: " + tag);
      }
    }

    private List<Object> readList(int depth) throws IOException {
      int length = input.readInt();
      if (length < 0) {
        throw new IOException("Negative remote resource list length");
      }
      arrayElements = addWithinLimit(
          arrayElements, length, MAX_ARRAY_ELEMENTS, "array element");
      List<Object> values = new ArrayList<>(length);
      for (int index = 0; index < length; index++) {
        values.add(readValue(depth + 1));
      }
      return values;
    }

    private Object readArray(int depth) throws IOException {
      Class<?> component = readType(depth);
      int length = input.readInt();
      if (length < 0) {
        throw new IOException("Negative remote resource array length");
      }
      arrayElements = addWithinLimit(
          arrayElements, length, MAX_ARRAY_ELEMENTS, "array element");
      Object array = Array.newInstance(component, length);
      if (component.isPrimitive()) {
        readPrimitiveArray(array, component, length);
      } else {
        for (int index = 0; index < length; index++) {
          Object value = readValue(depth + 1);
          try {
            Array.set(array, index, value);
          } catch (IllegalArgumentException e) {
            throw new IOException("Remote resource array element has the wrong type", e);
          }
        }
      }
      return array;
    }

    private Class<?> readType(int depth) throws IOException {
      requireDepth(depth);
      int tag = input.readUnsignedByte();
      if (tag == ARRAY) {
        return Array.newInstance(readType(depth + 1), 0).getClass();
      }
      Class<?> type = typeForTag(tag, input.readBoolean());
      if (type == null) {
        throw new IOException("Unknown remote resource array type");
      }
      return type;
    }

    private void readPrimitiveArray(Object array, Class<?> component, int length)
        throws IOException {
      for (int index = 0; index < length; index++) {
        if (component == boolean.class) {
          Array.setBoolean(array, index, input.readBoolean());
        } else if (component == char.class) {
          Array.setChar(array, index, input.readChar());
        } else if (component == byte.class) {
          Array.setByte(array, index, input.readByte());
        } else if (component == short.class) {
          Array.setShort(array, index, input.readShort());
        } else if (component == int.class) {
          Array.setInt(array, index, input.readInt());
        } else if (component == long.class) {
          Array.setLong(array, index, input.readLong());
        } else if (component == float.class) {
          Array.setFloat(array, index, input.readFloat());
        } else if (component == double.class) {
          Array.setDouble(array, index, input.readDouble());
        } else {
          throw new IOException("Unsupported primitive array type");
        }
      }
    }

    private ResourceId readResourceId() throws IOException {
      return new ResourceId(
          require(readNullableString(), "resource pool id"),
          readNullableString(), readNullableString(),
          require(readNullableString(), "resource name"));
    }

    private Resource readResource(int depth) throws IOException {
      Object id = readValue(depth);
      if (!(id instanceof ResourceId)) {
        throw new IOException("Remote resource has no resource id");
      }
      boolean serializable = input.readBoolean();
      String className = require(readNullableString(), "resource class name");
      return new Resource(null, (ResourceId) id, serializable, className);
    }

    private ColumnDef.TYPE readColumnType() throws IOException {
      int ordinal = input.readUnsignedByte();
      ColumnDef.TYPE[] values = ColumnDef.TYPE.values();
      if (ordinal >= values.length) {
        throw new IOException("Unknown remote column type");
      }
      return values[ordinal];
    }

    private String readNullableString() throws IOException {
      return input.readBoolean() ? readString() : null;
    }

    private String readString() throws IOException {
      int length = input.readInt();
      if (length < 0 || length > source.remaining()) {
        throw new IOException("Invalid remote resource string length");
      }
      stringBytes = addWithinLimit(stringBytes, length, MAX_STRING_BYTES, "string byte");
      byte[] bytes = new byte[length];
      input.readFully(bytes);
      return new String(bytes, StandardCharsets.UTF_8);
    }
  }

  private static int tagForType(Class<?> type) {
    if (type == boolean.class || type == Boolean.class) return BOOLEAN;
    if (type == char.class || type == Character.class) return CHARACTER;
    if (type == byte.class || type == Byte.class) return BYTE;
    if (type == short.class || type == Short.class) return SHORT;
    if (type == int.class || type == Integer.class) return INTEGER;
    if (type == long.class || type == Long.class) return LONG;
    if (type == float.class || type == Float.class) return FLOAT;
    if (type == double.class || type == Double.class) return DOUBLE;
    if (type == String.class) return STRING;
    if (type == ColumnDef.TYPE.class) return COLUMN_TYPE;
    if (type == ResourceId.class) return RESOURCE_ID;
    if (type == Resource.class) return RESOURCE;
    if (type == ColumnDef.class) return COLUMN_DEF;
    if (type == Row.class) return ROW;
    if (type == Object.class) return NULL; // Type descriptor only; NULL represents Object.class.
    return -1;
  }

  private static Class<?> typeForTag(int tag, boolean primitive) {
    if (primitive && tag != BOOLEAN && tag != CHARACTER && tag != BYTE && tag != SHORT
        && tag != INTEGER && tag != LONG && tag != FLOAT && tag != DOUBLE) {
      return null;
    }
    switch (tag) {
      case NULL: return Object.class;
      case STRING: return String.class;
      case BOOLEAN: return primitive ? boolean.class : Boolean.class;
      case CHARACTER: return primitive ? char.class : Character.class;
      case BYTE: return primitive ? byte.class : Byte.class;
      case SHORT: return primitive ? short.class : Short.class;
      case INTEGER: return primitive ? int.class : Integer.class;
      case LONG: return primitive ? long.class : Long.class;
      case FLOAT: return primitive ? float.class : Float.class;
      case DOUBLE: return primitive ? double.class : Double.class;
      case COLUMN_TYPE: return ColumnDef.TYPE.class;
      case RESOURCE_ID: return ResourceId.class;
      case RESOURCE: return Resource.class;
      case COLUMN_DEF: return ColumnDef.class;
      case ROW: return Row.class;
      default: return null;
    }
  }

  private static void requireDepth(int depth) throws IOException {
    if (depth > MAX_DEPTH) {
      throw new IOException("Remote resource response exceeds nesting depth");
    }
  }

  private static <T> T require(T value, String name) throws IOException {
    if (value == null) {
      throw new IOException("Remote resource response has no " + name);
    }
    return value;
  }

  private static int addWithinLimit(int current, int amount, int limit, String kind)
      throws IOException {
    if (amount < 0 || current > limit - amount) {
      throw new IOException("Remote resource response exceeds the " + kind + " limit");
    }
    return current + amount;
  }

  private static final class BoundedOutputStream extends OutputStream {
    private final int limit;
    private final ByteArrayOutputStream delegate = new ByteArrayOutputStream();

    private BoundedOutputStream(int limit) {
      this.limit = limit;
    }

    @Override
    public void write(int value) throws IOException {
      reserve(1);
      delegate.write(value);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      reserve(length);
      delegate.write(bytes, offset, length);
    }

    private void reserve(int length) throws IOException {
      if (length < 0 || delegate.size() > limit - length) {
        throw new IOException("Remote resource response exceeds the byte limit");
      }
    }

    private byte[] toByteArray() {
      return delegate.toByteArray();
    }
  }

  private static final class ByteBufferInputStream extends java.io.InputStream {
    private final ByteBuffer source;

    private ByteBufferInputStream(ByteBuffer source) {
      this.source = source;
    }

    @Override
    public int read() {
      return source.hasRemaining() ? source.get() & 0xff : -1;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) {
      if (!source.hasRemaining()) {
        return -1;
      }
      int count = Math.min(length, source.remaining());
      source.get(bytes, offset, count);
      return count;
    }
  }
}
