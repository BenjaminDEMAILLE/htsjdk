package htsjdk.samtools.cram.compression.nametokenisation;

import htsjdk.samtools.cram.CRAMException;
import htsjdk.samtools.cram.compression.CompressionUtils;
import htsjdk.samtools.cram.compression.rans.RANSNx16Decode;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * CRAM 3.1 NameTokenisation decoder, used to compress read names in CRAM files. The NameTokeniser codec exploits
 * the fact that read names typically follow a structured pattern consisting of alternating alpha and numeric
 * components (i.e., "H0164ALXX140820:2:1101:17727:54981") that can be tokenised and then encoded as one or more
 * differences relative to a previously tokenised name.
 *
 * Uses the rAnsNx16 and/or range codecs internally to compress the resulting token streams.
 */
public class NameTokenisationDecode {
    public static final byte NAME_SEPARATOR = 0;

    public static final int DEFAULT_POSITION_ALLOCATION = 30;

    // Reusable rANS decoder — avoids allocating 1MB+ of arrays per token stream
    private final RANSNx16Decode sharedRansDecoder = new RANSNx16Decode();

    /**
     * Uncompress the compressed name data in the input buffer. Return is a byte[] containing the read names,
     * each separated by the byte value specified by nameSeparator, including a terminating separator.
     * @param inBuffer the buffer to uncompress
     * @param nameSeparator the name separator byte to use in the output buffer
     * @return the uncompressed read names
     */
    public byte[] uncompress(final ByteBuffer inBuffer, final byte nameSeparator) {
        inBuffer.order(ByteOrder.LITTLE_ENDIAN);
        final int uncompressedLength = inBuffer.getInt();

        final int numNames = inBuffer.getInt() & 0xFFFFFFFF;
        final int useArith = inBuffer.get() & 0xFF;
        final TokenStreams tokenStreams = new TokenStreams(inBuffer, useArith, numNames, sharedRansDecoder);

        // Each name is decoded into a scratch buffer and then copied into the output, where later names find
        // the tokens they refer to (MATCH, DELTA, DUP) through the offsets kept in DecodedNames.
        final DecodedNames decodedNames =
                new DecodedNames(CompressionUtils.allocateByteBuffer(uncompressedLength), numNames);
        for (int i = 0; i < numNames; i++) {
            decodeSingleName(tokenStreams, decodedNames, i);
            decodedNames.output.put(nameSeparator);
        }
        return decodedNames.output.array();
    }

    private void decodeSingleName(
            final TokenStreams tokenStreams, final DecodedNames decodedNames, final int currentNameIndex) {
        // consult tokenStreams[0, TokenStreams.TOKEN_TYPE] to determine if this name uses dup or diff, and either
        // way, determine the reference name from which we will construct this name
        final byte referenceType =
                tokenStreams.getStream(0, TokenStreams.TOKEN_TYPE).get();
        final ByteBuffer distStream = tokenStreams.getStream(0, referenceType);
        final int referenceName = currentNameIndex - distStream.getInt() & 0xFFFFFFFF;

        decodedNames.startName();
        if (referenceType == TokenStreams.TOKEN_DUP) {
            // reuse the tokens of the reference name for this name (in case there is a future instance of this
            // same name that refers to THIS name's tokens), and copy the reference name's bytes
            decodedNames.duplicateName(referenceName);
            return;
        } else if (referenceType != TokenStreams.TOKEN_DIFF) {
            throw new CRAMException(String.format(
                    "Invalid nameType %s. nameType must be either TOKEN_DIFF or TOKEN_DUP", referenceType));
        }

        byte type = -1;

        // start at position 1; at position 0, there is only nameType information
        for (int tokenPos = 1; type != TokenStreams.TOKEN_END; tokenPos++) {
            type = tokenStreams.getStream(tokenPos, TokenStreams.TOKEN_TYPE).get();

            switch (type) {
                case TokenStreams.TOKEN_CHAR:
                    decodedNames.append(tokenStreams
                            .getStream(tokenPos, TokenStreams.TOKEN_CHAR)
                            .get());
                    break;
                case TokenStreams.TOKEN_STRING:
                    readString(tokenStreams.getStream(tokenPos, TokenStreams.TOKEN_STRING), decodedNames);
                    break;
                case TokenStreams.TOKEN_DIGITS:
                    decodedNames.appendDecimal(getDigitsToken(tokenStreams, tokenPos, TokenStreams.TOKEN_DIGITS), 0);
                    break;
                case TokenStreams.TOKEN_DIGITS0:
                    final long digits0Token = getDigitsToken(tokenStreams, tokenPos, TokenStreams.TOKEN_DIGITS0);
                    final int lenDigits0Token = tokenStreams
                                    .getStream(tokenPos, TokenStreams.TOKEN_DZLEN)
                                    .get()
                            & 0xFF;
                    decodedNames.appendDecimal(digits0Token, lenDigits0Token);
                    break;
                case TokenStreams.TOKEN_DELTA:
                    decodedNames.appendDecimal(
                            getDeltaToken(
                                    tokenStreams, tokenPos, TokenStreams.TOKEN_DELTA, decodedNames, referenceName),
                            0);
                    break;
                case TokenStreams.TOKEN_DELTA0:
                    final long delta0Token = getDeltaToken(
                            tokenStreams, tokenPos, TokenStreams.TOKEN_DELTA0, decodedNames, referenceName);
                    final int lenDelta0Token = decodedNames.tokenLength(referenceName, tokenPos);
                    decodedNames.appendDecimal(delta0Token, lenDelta0Token);
                    break;
                case TokenStreams.TOKEN_MATCH:
                    decodedNames.appendToken(referenceName, tokenPos);
                    break;
                case TokenStreams.TOKEN_END: // tolerate END, it will terminates the enclosing loop
                    break;
                case TokenStreams.TOKEN_NOP:
                    // no-op token, inserted by the writer to take up space to keep the streams aligned
                    break;

                // fall through - these shouldn't be present at this point in the stream
                case TokenStreams.TOKEN_TYPE:
                case TokenStreams.TOKEN_DUP: // position 0 only
                case TokenStreams.TOKEN_DIFF: // position 0 only
                case TokenStreams.TOKEN_DZLEN: // gets consumed as part of processing TOKEN_DIGITS0
                default:
                    throw new CRAMException(String.format(
                            "Invalid tokenType : %s. tokenType must be one of the valid token types", type));
            }
            decodedNames.endToken();
        }
        decodedNames.endName();
    }

    private long getDeltaToken(
            final TokenStreams tokenStreams,
            final int tokenPosition,
            final byte tokenType,
            final DecodedNames decodedNames,
            final int prevNameIndex) {
        if (tokenType != TokenStreams.TOKEN_DELTA && tokenType != TokenStreams.TOKEN_DELTA0) {
            throw new CRAMException(
                    String.format("Invalid delta tokenType %s must be either TOKEN_DELTA or TOKEN_DELTA0", tokenType));
        }

        try {
            final int prevTokenInt = decodedNames.parseToken(prevNameIndex, tokenPosition);
            final int deltaTokenValue =
                    tokenStreams.getStream(tokenPosition, tokenType).get() & 0xFF;
            return prevTokenInt + deltaTokenValue;
        } catch (final NumberFormatException e) {
            throw new CRAMException(String.format(
                    "The token in the prior name must be of type %s",
                    tokenType == TokenStreams.TOKEN_DELTA ? "DIGITS or DELTA" : "DIGITS0 or DELTA0", e));
        }
    }

    private long getDigitsToken(final TokenStreams tokenStreams, final int tokenPosition, final byte tokenType) {
        if (tokenType != TokenStreams.TOKEN_DIGITS && tokenType != TokenStreams.TOKEN_DIGITS0) {
            throw new CRAMException(String.format(
                    "Invalid tokenType: %s tokenType must be either TOKEN_DIGITS or TOKEN_DIGITS0", tokenType));
        }
        final ByteBuffer digitsByteBuffer = tokenStreams.getStream(tokenPosition, tokenType);
        return digitsByteBuffer.getInt() & 0xFFFFFFFFL;
    }

    private void readString(final ByteBuffer inputBuffer, final DecodedNames decodedNames) {
        // count the number of bytes in the next string, then copy them straight from the stream
        int pos = inputBuffer.position();
        int count = pos;
        while (inputBuffer.get(count) != 0) {
            count++;
        }
        decodedNames.append(
                inputBuffer.array(),
                pos + inputBuffer.arrayOffset(), // include the offset since we're using the underlying array directly
                count - pos);
        inputBuffer.position(count + 1); // skip over the null
    }

    /**
     * The names decoded so far, held in the output buffer, and where their tokens are. Name i starts at
     * {@code nameStarts[i]} in the output; its tokens end at the offsets {@code tokenEnds[firstTokens[i] ..
     * firstTokens[i] + tokenCounts[i] - 1]}, which are relative to the start of the name. Every token position
     * read from the streams has an entry, END and NOP included, so token position p (counted from 1, as in the
     * streams) is entry p - 1. A name that duplicates another shares that name's entries.
     */
    private static final class DecodedNames {
        final ByteBuffer output;
        final byte[] outputArray;
        private int[] nameStarts;
        private int[] firstTokens;
        private int[] tokenCounts;
        private int[] tokenEnds = new int[DEFAULT_POSITION_ALLOCATION];
        private int numTokenEnds;
        private int numDecodedNames;

        // the name being decoded; it is copied to the output once complete
        private byte[] name = new byte[256];
        private int nameLength;
        private int nameFirstToken;

        DecodedNames(final ByteBuffer output, final int numNames) {
            this.output = output;
            this.outputArray = output.array();
            final int initialCapacity = Math.min(numNames, 1 << 16);
            nameStarts = new int[initialCapacity];
            firstTokens = new int[initialCapacity];
            tokenCounts = new int[initialCapacity];
        }

        void startName() {
            if (numDecodedNames == nameStarts.length) {
                final int capacity = Math.max(16, nameStarts.length * 2);
                nameStarts = Arrays.copyOf(nameStarts, capacity);
                firstTokens = Arrays.copyOf(firstTokens, capacity);
                tokenCounts = Arrays.copyOf(tokenCounts, capacity);
            }
            nameLength = 0;
            nameFirstToken = numTokenEnds;
        }

        /** Give the name being decoded the reference name's tokens and bytes, and copy it to the output. */
        void duplicateName(final int referenceName) {
            checkNameIndex(referenceName);
            final int start = output.position();
            output.put(
                    outputArray,
                    nameStarts[referenceName],
                    tokenCounts[referenceName] == 0
                            ? 0
                            : tokenEnds[firstTokens[referenceName] + tokenCounts[referenceName] - 1]);
            nameStarts[numDecodedNames] = start;
            firstTokens[numDecodedNames] = firstTokens[referenceName];
            tokenCounts[numDecodedNames] = tokenCounts[referenceName];
            numDecodedNames++;
        }

        /** Copy the name being decoded to the output and record it. */
        void endName() {
            nameStarts[numDecodedNames] = output.position();
            output.put(name, 0, nameLength);
            firstTokens[numDecodedNames] = nameFirstToken;
            tokenCounts[numDecodedNames] = numTokenEnds - nameFirstToken;
            numDecodedNames++;
        }

        void endToken() {
            if (numTokenEnds == tokenEnds.length) {
                tokenEnds = Arrays.copyOf(tokenEnds, tokenEnds.length * 2);
            }
            tokenEnds[numTokenEnds++] = nameLength;
        }

        void append(final byte b) {
            ensureNameCapacity(1);
            name[nameLength++] = b;
        }

        void append(final byte[] bytes, final int offset, final int length) {
            ensureNameCapacity(length);
            System.arraycopy(bytes, offset, name, nameLength, length);
            nameLength += length;
        }

        /** Append the token at tokenPosition (counted from 1) of an earlier name. */
        void appendToken(final int nameIndex, final int tokenPosition) {
            final int entry = tokenEntry(nameIndex, tokenPosition);
            final int start = tokenStart(nameIndex, entry);
            append(outputArray, start, nameStarts[nameIndex] + tokenEnds[entry] - start);
        }

        int tokenLength(final int nameIndex, final int tokenPosition) {
            final int entry = tokenEntry(nameIndex, tokenPosition);
            return nameStarts[nameIndex] + tokenEnds[entry] - tokenStart(nameIndex, entry);
        }

        /** Parse the token at tokenPosition of an earlier name as {@link Integer#parseInt(String)} does. */
        int parseToken(final int nameIndex, final int tokenPosition) {
            final int entry = tokenEntry(nameIndex, tokenPosition);
            final int start = tokenStart(nameIndex, entry);
            final int end = nameStarts[nameIndex] + tokenEnds[entry];
            // up to 9 decimal digits always fit in an int; anything else goes through Integer.parseInt
            if (end > start && end - start <= 9) {
                int value = 0;
                for (int i = start; i < end; i++) {
                    final int digit = outputArray[i] - '0';
                    if (digit < 0 || digit > 9) {
                        return Integer.parseInt(
                                new String(outputArray, start, end - start, StandardCharsets.ISO_8859_1));
                    }
                    value = value * 10 + digit;
                }
                return value;
            }
            return Integer.parseInt(new String(outputArray, start, end - start, StandardCharsets.ISO_8859_1));
        }

        /** Append the decimal digits of value, left-padded with zeros to at least width bytes. */
        void appendDecimal(final long value, final int width) {
            final String digits = Long.toString(value);
            for (int i = digits.length(); i < width; i++) {
                append((byte) '0');
            }
            ensureNameCapacity(digits.length());
            for (int i = 0; i < digits.length(); i++) {
                name[nameLength++] = (byte) digits.charAt(i);
            }
        }

        private void ensureNameCapacity(final int extra) {
            if (nameLength + extra > name.length) {
                name = Arrays.copyOf(name, Math.max(name.length * 2, nameLength + extra));
            }
        }

        private void checkNameIndex(final int nameIndex) {
            if (nameIndex < 0 || nameIndex >= numDecodedNames) {
                throw new IndexOutOfBoundsException(
                        String.format("Index %d out of bounds for length %d", nameIndex, numDecodedNames));
            }
        }

        private int tokenEntry(final int nameIndex, final int tokenPosition) {
            checkNameIndex(nameIndex);
            if (tokenPosition - 1 >= tokenCounts[nameIndex]) {
                throw new IndexOutOfBoundsException(String.format(
                        "Index %d out of bounds for length %d", tokenPosition - 1, tokenCounts[nameIndex]));
            }
            return firstTokens[nameIndex] + tokenPosition - 1;
        }

        private int tokenStart(final int nameIndex, final int entry) {
            return nameStarts[nameIndex] + (entry == firstTokens[nameIndex] ? 0 : tokenEnds[entry - 1]);
        }
    }
}
