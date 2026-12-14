"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.FitMessageReaderError = void 0;
exports.getFitBaseTypeId = getFitBaseTypeId;
exports.readFitUnsignedField = readFitUnsignedField;
exports.readFitStringField = readFitStringField;
exports.readFitMessages = readFitMessages;
exports.fitTimestampToUnixMilliseconds = fitTimestampToUnixMilliseconds;
let FIT_EPOCH_MS = 631065600000;
let FIT_BASE_TYPE_WIDTHS = new Map([
    [0, 1],
    [1, 1],
    [2, 1],
    [3, 2],
    [4, 2],
    [5, 4],
    [6, 4],
    [7, 1],
    [8, 4],
    [9, 8],
    [10, 1],
    [11, 2],
    [12, 4],
    [13, 1],
    [14, 8],
    [15, 8],
    [16, 8],
]);
let FIT_UNSIGNED_SCALAR_BASE_TYPES = new Set([0, 2, 4, 6, 10, 11, 12, 13]);
let CRC_TABLE = [
    0,
    0xCC01,
    0xD801,
    0x1400,
    0xF001,
    0x3C00,
    0x2800,
    0xE401,
    0xA001,
    0x6C00,
    0x7800,
    0xB401,
    0x5000,
    0x9C01,
    0x8801,
    0x4400,
];
/** Error thrown when the strict raw-message reader rejects a FIT input. */
// ARETE: ES6 subset used by the interpreted Android runtime.
function FitMessageReaderError(code) {
    let error = new Error(code);
    error.name = 'FitMessageReaderError';
    error.code = code;
    return error;
}
exports.FitMessageReaderError = FitMessageReaderError;
function calculateCRC(bytes) {
    let value = 0;
    for (let byte of bytes) {
        value = (value >>> 4) ^ CRC_TABLE[value & 15] ^ CRC_TABLE[byte & 15];
        value = (value >>> 4) ^ CRC_TABLE[value & 15] ^ CRC_TABLE[byte >>> 4];
    }
    return value;
}
/** Returns the five-bit FIT base-type identifier, or null for reserved/unknown values. */
function getFitBaseTypeId(baseType) {
    if (!Number.isInteger(baseType) || baseType < 0 || baseType > 0xFF) {
        return null;
    }
    if (baseType & 0x60) {
        return null;
    }
    let id = baseType & 0x1F;
    return FIT_BASE_TYPE_WIDTHS.has(id) ? id : null;
}
function isValidFieldDefinition(field) {
    let baseTypeId = getFitBaseTypeId(field.baseType);
    let width = baseTypeId === null
        ? undefined
        : FIT_BASE_TYPE_WIDTHS.get(baseTypeId);
    return width !== undefined
        && field.size > 0
        && (baseTypeId === 7 || field.size % width === 0);
}
/**
 * Reads an unsigned one-, two-, or four-byte raw field without profile scaling.
 * @returns The raw value, or undefined for a missing field or FIT invalid sentinel.
 * @throws TypeError if a present field does not match the expected width/type.
 */
function readFitUnsignedField(field, expectedBaseType, size, littleEndian) {
    if (!field) {
        return undefined;
    }
    let expectedType = getFitBaseTypeId(expectedBaseType);
    let actualType = getFitBaseTypeId(field.baseType);
    let compatibleByte = size === 1
        && expectedType !== null
        && actualType !== null
        && [0, 2, 13].includes(expectedType)
        && [0, 2, 13].includes(actualType);
    if (expectedType === null
        || actualType === null
        || !FIT_UNSIGNED_SCALAR_BASE_TYPES.has(expectedType)
        || FIT_BASE_TYPE_WIDTHS.get(expectedType) !== size
        || field.size !== size
        || !(field.bytes instanceof Uint8Array)
        || field.bytes.byteLength !== field.size
        || (actualType !== expectedType && !compatibleByte)) {
        throw new TypeError('FIT field does not match the expected unsigned type');
    }
    let view = new DataView(field.bytes.buffer, field.bytes.byteOffset, field.bytes.byteLength);
    let value = size === 1
        ? view.getUint8(0)
        : size === 2
            ? view.getUint16(0, littleEndian)
            : view.getUint32(0, littleEndian);
    let invalid = [10, 11, 12].includes(expectedType)
        ? 0
        : size === 1
            ? 0xFF
            : size === 2
                ? 0xFFFF
                : 0xFFFFFFFF;
    return value === invalid ? undefined : value;
}
/**
 * Reads UTF-8 bytes, removes trailing NUL padding, and preserves interior NUL separators.
 * @returns The decoded string, or undefined when the field is absent or empty after removing trailing NULs.
 * @throws TypeError for an incompatible field or invalid UTF-8.
 */
function readFitStringField(field) {
    if (!field) {
        return undefined;
    }
    if (getFitBaseTypeId(field.baseType) !== 7
        || field.size <= 0
        || !(field.bytes instanceof Uint8Array)
        || field.bytes.byteLength !== field.size) {
        throw new TypeError('FIT field is not a string');
    }
    let value = new TextDecoder('utf-8', {
        fatal: true,
        ignoreBOM: true,
    }).decode(field.bytes).replace(/\0+$/, '');
    return value || undefined;
}
function readTimestamp(field, bytes, littleEndian) {
    if (field.size !== 4 || (field.baseType & 0x1F) !== 6) {
        throw new FitMessageReaderError('invalid_structure');
    }
    let value = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength).getUint32(0, littleEndian);
    return value === 0xFFFFFFFF ? undefined : value;
}
function validateOptions(options) {
    var _a;
    if (!options || typeof options !== 'object' || Array.isArray(options)) {
        throw new FitMessageReaderError('invalid_input');
    }
    let maxInputBytes = (_a = options.maxInputBytes) !== null && _a !== void 0 ? _a : Number.POSITIVE_INFINITY;
    if (maxInputBytes !== Number.POSITIVE_INFINITY
        && (!Number.isSafeInteger(maxInputBytes) || maxInputBytes < 0)) {
        throw new FitMessageReaderError('invalid_input');
    }
    if (options.messageNumbers === undefined) {
        return { maxInputBytes };
    }
    if (!Array.isArray(options.messageNumbers)) {
        throw new FitMessageReaderError('invalid_input');
    }
    let selectedMessages = new Set();
    for (let messageNumber of options.messageNumbers) {
        if (!Number.isSafeInteger(messageNumber)
            || messageNumber < 0
            || messageNumber > 0xFFFF) {
            throw new FitMessageReaderError('invalid_input');
        }
        selectedMessages.add(messageNumber);
    }
    return { maxInputBytes, selectedMessages };
}
/**
 * Strictly validates a FIT file and retains raw fields for selected messages.
 * This entry point does not load the semantic FIT profile or format field values.
 * It accepts one complete FIT input, including its CRC; there is no force/recovery mode.
 *
 * @returns Selected messages in wire order, with defensive byte copies, plus
 * nonfatal timestamp issues. Native timestamps use FIT seconds rather than Unix time.
 * @throws FitMessageReaderError for invalid input/options, a size-limit violation,
 * header/checksum errors or invalid message structure.
 */
function readFitMessages(input, options = {}) {
    var _a;
    let { maxInputBytes, selectedMessages } = validateOptions(options);
    if (!(input instanceof ArrayBuffer) && !(input instanceof Uint8Array)) {
        throw new FitMessageReaderError('invalid_input');
    }
    let bytes = input instanceof Uint8Array ? input : new Uint8Array(input);
    if (bytes.length > maxInputBytes) {
        throw new FitMessageReaderError('input_limit');
    }
    if (bytes.length < 14) {
        throw new FitMessageReaderError('invalid_header');
    }
    let view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    let headerSize = bytes[0];
    if (headerSize !== 12 && headerSize !== 14) {
        throw new FitMessageReaderError('invalid_header');
    }
    let dataEnd = headerSize + view.getUint32(4, true);
    let protocolMajorVersion = bytes[1] >>> 4;
    // ARETE: two official Garmin Python SDK fixtures identify protocol 2 with byte 0x02.
    // Accept that encoding specifically and retain the header, file CRC and structural checks.
    if ((protocolMajorVersion !== 1 && protocolMajorVersion !== 2 && bytes[1] !== 0x02)
        || bytes[8] !== 0x2E
        || bytes[9] !== 0x46
        || bytes[10] !== 0x49
        || bytes[11] !== 0x54
        || dataEnd + 2 !== bytes.length) {
        throw new FitMessageReaderError('invalid_header');
    }
    if (headerSize === 14
        && view.getUint16(12, true) !== 0
        && calculateCRC(bytes.subarray(0, 12)) !== view.getUint16(12, true)) {
        throw new FitMessageReaderError('invalid_crc');
    }
    if (calculateCRC(bytes.subarray(0, dataEnd)) !== view.getUint16(dataEnd, true)) {
        throw new FitMessageReaderError('invalid_crc');
    }
    let definitions = new Map();
    let messageIndexes = new Map();
    let messages = [];
    // ARETE: deliver selected messages immediately and bound total selected fields on Android.
    let selectedCount = 0;
    let issues = [];
    let cursor = headerSize;
    let lastTimestamp;
    let take = (size) => {
        if (cursor + size > dataEnd) {
            throw new FitMessageReaderError('invalid_structure');
        }
        let value = bytes.subarray(cursor, cursor + size);
        cursor += size;
        return value;
    };
    // `take` owns bounds checking and advances the shared cursor for every record component.
    // eslint-disable-next-line no-unmodified-loop-condition
    while (cursor < dataEnd) {
        let recordHeader = take(1)[0];
        let compressed = (recordHeader & 0x80) !== 0;
        let localMessageNumber = compressed
            ? (recordHeader >> 5) & 3
            : recordHeader & 15;
        if (!compressed && (recordHeader & 0x10) !== 0) {
            throw new FitMessageReaderError('invalid_structure');
        }
        if (!compressed && (recordHeader & 0x40) !== 0) {
            let definitionHeader = take(5);
            if (definitionHeader[0] !== 0 || definitionHeader[1] > 1) {
                throw new FitMessageReaderError('invalid_structure');
            }
            let littleEndian = definitionHeader[1] === 0;
            let globalMessageNumber = littleEndian
                ? definitionHeader[2] | (definitionHeader[3] << 8)
                : (definitionHeader[2] << 8) | definitionHeader[3];
            let selected = selectedMessages === undefined
                || selectedMessages.has(globalMessageNumber);
            let readFields = (count) => {
                let fields = [];
                let fieldNumbers = new Set();
                for (let index = 0; index < count; index++) {
                    let raw = take(3);
                    let field = {
                        fieldNumber: raw[0],
                        size: raw[1],
                        baseType: raw[2],
                    };
                    if (fieldNumbers.has(field.fieldNumber)
                        || field.size === 0
                        || (selected && !isValidFieldDefinition(field))) {
                        throw new FitMessageReaderError('invalid_structure');
                    }
                    fieldNumbers.add(field.fieldNumber);
                    fields.push(field);
                }
                return fields;
            };
            let fields = readFields(definitionHeader[4]);
            let developerFields = [];
            if ((recordHeader & 0x20) !== 0) {
                let developerFieldKeys = new Set();
                let count = take(1)[0];
                for (let index = 0; index < count; index++) {
                    let raw = take(3);
                    let key = `${raw[2]}:${raw[0]}`;
                    if (raw[1] === 0 || developerFieldKeys.has(key)) {
                        throw new FitMessageReaderError('invalid_structure');
                    }
                    developerFieldKeys.add(key);
                    developerFields.push({
                        fieldNumber: raw[0],
                        size: raw[1],
                        developerDataIndex: raw[2],
                    });
                }
            }
            definitions.set(localMessageNumber, {
                globalMessageNumber,
                littleEndian,
                fields,
                developerFields,
            });
            continue;
        }
        if (!compressed && (recordHeader & 0x20) !== 0) {
            throw new FitMessageReaderError('invalid_structure');
        }
        let definition = definitions.get(localMessageNumber);
        if (!definition) {
            throw new FitMessageReaderError('invalid_structure');
        }
        let messageIndex = (_a = messageIndexes.get(definition.globalMessageNumber)) !== null && _a !== void 0 ? _a : 0;
        messageIndexes.set(definition.globalMessageNumber, messageIndex + 1);
        let selected = selectedMessages === undefined
            || selectedMessages.has(definition.globalMessageNumber);
        if (selected && ++selectedCount > 92000) {
            throw new FitMessageReaderError('input_limit');
        }
        let timestamp;
        let compressedTimestamp;
        if (compressed) {
            // The official Java SDK reads compressed definitions without a timestamp field.
            // Retain compatibility with definitions declaring it first but omitting it from the payload.
            let timestampField = definition.fields.find(field => field.fieldNumber === 253);
            if (lastTimestamp === undefined || (timestampField && (timestampField !== definition.fields[0]
                || timestampField.baseType !== 0x86 || timestampField.size !== 4))) {
                throw new FitMessageReaderError('invalid_structure');
            }
            timestamp = Math.floor(lastTimestamp / 32) * 32 + (recordHeader & 31);
            if (timestamp < lastTimestamp) {
                timestamp += 32;
            }
            if (timestamp >= 0xFFFFFFFF) {
                throw new FitMessageReaderError('invalid_structure');
            }
            lastTimestamp = timestamp;
            compressedTimestamp = timestamp;
        }
        let fields = [];
        for (let field of definition.fields) {
            if (compressed && field.fieldNumber === 253) {
                continue;
            }
            let raw = take(field.size);
            if (field.fieldNumber === 253) {
                try {
                    timestamp = readTimestamp(field, raw, definition.littleEndian);
                    lastTimestamp = timestamp;
                }
                catch (_b) {
                    lastTimestamp = undefined;
                    issues.push({
                        code: 'invalid_timestamp',
                        globalMessageNumber: definition.globalMessageNumber,
                        messageIndex,
                    });
                }
            }
            if (selected) {
                fields.push(Object.assign(Object.assign({}, field), { bytes: options.onMessage ? raw : raw.slice() }));
            }
        }
        let developerFields = [];
        for (let field of definition.developerFields) {
            let raw = take(field.size);
            if (selected) {
                developerFields.push(Object.assign(Object.assign({}, field), { bytes: options.onMessage ? raw : raw.slice() }));
            }
        }
        if (selected) {
            let message = { globalMessageNumber: definition.globalMessageNumber, messageIndex,
                littleEndian: definition.littleEndian, timestamp, compressedTimestamp, fields, developerFields };
            if (options.onMessage) options.onMessage(message);
            else messages.push(message);
        }
    }
    return {
        protocolVersion: bytes[1],
        profileVersion: view.getUint16(2, true),
        messages,
        issues,
    };
}
/**
 * Converts a native FIT timestamp to Unix milliseconds, suitable for new Date().
 * @throws RangeError for a non-integer or a value outside the valid FIT uint32 timestamp range.
 */
function fitTimestampToUnixMilliseconds(timestamp) {
    if (!Number.isSafeInteger(timestamp) || timestamp < 0 || timestamp >= 0xFFFFFFFF) {
        throw new RangeError('FIT timestamp must be an integer between 0 and 4294967294');
    }
    return FIT_EPOCH_MS + timestamp * 1000;
}
