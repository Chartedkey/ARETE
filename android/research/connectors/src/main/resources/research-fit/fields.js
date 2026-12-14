// The binary definitions, compressed timestamps, field boundaries and CRC are handled by readFitMessages.
// These tables map documented standard profile fields. Developer fields stay in the original file.
function projectFit(base64, byteCount) {
    let alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let bytes = new Uint8Array(byteCount);
    for (let i = 0, j = 0; j < byteCount; i += 4) {
        let a = alphabet.indexOf(base64[i]);
        let b = alphabet.indexOf(base64[i + 1]);
        let c = alphabet.indexOf(base64[i + 2]);
        let d = alphabet.indexOf(base64[i + 3]);
        bytes[j++] = (a << 2) | (b >>> 4);
        if (j < byteCount) bytes[j++] = (b << 4) | (c >>> 2);
        if (j < byteCount) bytes[j++] = (c << 6) | d;
    }

    let output = { records: [], sessions: [], laps: [], events: [], sets: [] };
    let seconds = 1000;
    let degrees = 180 / 2147483648;

    // [stable measurement code, unit, native field, FIT base type, scale divisor, physical offset]
    let recorded = [
        ["latitude", "deg", 0, 133, 1 / degrees], ["longitude", "deg", 1, 133, 1 / degrees],
        ["altitude", "m", 78, 134, 5, -500], ["altitude", "m", 2, 132, 5, -500],
        ["heart_rate", "bpm", 3, 2], ["cadence", "rpm", 4, 2],
        ["cadence_fraction", "rpm", 53, 2, 128], ["distance", "m", 5, 134, 100],
        ["speed", "m/s", 73, 134, 1000], ["speed", "m/s", 6, 132, 1000],
        ["power", "W", 7, 132], ["temperature", "C", 13, 1],
        ["vertical_oscillation", "mm", 39, 132, 10], ["ground_contact_ratio", "%", 40, 132, 100],
        ["ground_contact_time", "ms", 41, 132, 10], ["vertical_ratio", "%", 83, 132, 100],
        ["ground_contact_balance", "%", 84, 132, 100], ["step_length", "mm", 85, 132, 10]
    ];
    let common = [
        ["elapsed_time", "s", 7, 134, seconds], ["duration", "s", 8, 134, seconds],
        ["distance", "m", 9, 134, 100], ["energy", "kcal", 11, 132]
    ];
    let session = common.concat([
        ["moving_time", "s", 59, 134, seconds], ["heart_rate_avg", "bpm", 16, 2],
        ["heart_rate_max", "bpm", 17, 2], ["speed_avg", "m/s", 124, 134, 1000],
        ["speed_avg", "m/s", 14, 132, 1000], ["speed_max", "m/s", 125, 134, 1000],
        ["speed_max", "m/s", 15, 132, 1000], ["power_avg", "W", 20, 132],
        ["power_max", "W", 21, 132], ["ascent", "m", 22, 132], ["descent", "m", 23, 132],
        ["training_effect_aerobic", "score", 24, 2, 10], ["training_effect_anaerobic", "score", 137, 2, 10],
        ["training_load", "score", 168, 133, 65536]
    ]);
    let lap = common.concat([
        ["moving_time", "s", 52, 134, seconds], ["heart_rate_avg", "bpm", 15, 2],
        ["heart_rate_max", "bpm", 16, 2], ["speed_avg", "m/s", 110, 134, 1000],
        ["speed_avg", "m/s", 13, 132, 1000], ["speed_max", "m/s", 111, 134, 1000],
        ["speed_max", "m/s", 14, 132, 1000], ["power_avg", "W", 19, 132],
        ["power_max", "W", 20, 132], ["ascent", "m", 21, 132], ["descent", "m", 22, 132]
    ]);
    let set = [
        ["duration", "s", 0, 134, seconds], ["repetitions", "count", 3, 132], ["weight", "kg", 4, 132, 16],
        ["weight_display_unit", "fit_code", 9, 132]
    ];

    function value(field, type, little, index) {
        if (!field || field.baseType !== type) return undefined;
        let chunk = field.bytes;
        let width = type === 132 ? 2 : type === 133 || type === 134 ? 4 : 1;
        if (chunk.length < (index + 1) * width) return undefined;
        // A fresh view avoids Rhino losing the backing offset in a nested subarray.
        let scalar = new Uint8Array(width);
        let rawView = new DataView(chunk.buffer, chunk.byteOffset, chunk.byteLength);
        for (let i = 0; i < width; i++) scalar[i] = rawView.getUint8(index * width + i);
        if (type !== 133 && type !== 1) {
            return exports.readFitUnsignedField({baseType: type, size: width, bytes: scalar}, type, width, little);
        }
        let view = new DataView(scalar.buffer);
        let signed = type === 1 ? view.getInt8(0) : view.getInt32(0, little);
        return signed === (type === 1 ? 127 : 2147483647) ? undefined : signed;
    }

    function timestamp(raw) {
        // FIT reserves values below 0x10000000 for relative/system time.
        return raw >= 0x10000000 ? exports.fitTimestampToUnixMilliseconds(raw) : null;
    }

    function consume(msg) {
        let byNumber = {};
        for (let field of msg.fields) byNumber[field.fieldNumber] = field;
        let get = (number, type) => value(byNumber[number], type, msg.littleEndian, 0);
        let collection = (number) => {
            let field = byNumber[number];
            let result = [];
            if (field && field.baseType === 132) {
                for (let i = 0; i < field.bytes.length / 2; i++) result.push(value(field, 132, msg.littleEndian, i));
            }
            return result;
        };
        let measures = (spec) => {
            let result = {};
            for (let item of spec) {
                let [name, unit, number, type, scale, offset] = item;
                if (Object.prototype.hasOwnProperty.call(result, name)) continue;
                let raw = get(number, type);
                if (raw === undefined || (name === "weight" && raw === 0)) continue;
                result[name] = [raw / (scale || 1) + (offset || 0), unit];
            }
            return result;
        };
        let end = timestamp(msg.timestamp);
        switch (msg.globalMessageNumber) {
            case 0:
                if (get(0, 0) === 4) {
                    output.activityFile = true;
                    let manufacturer = get(1, 132);
                    let product = get(2, 132);
                    if (manufacturer !== undefined && product !== undefined) output.fileCreator = [manufacturer, product];
                }
                break;
            case 18:
                output.sessions.push({ start: timestamp(get(2, 134)), end, sport: get(5, 0), metrics: measures(session) });
                break;
            case 19:
                output.laps.push({ start: timestamp(get(2, 134)), end, metrics: measures(lap) });
                break;
            case 20:
                if (end !== null) output.records.push({ time: end, metrics: measures(recorded) });
                break;
            case 21:
                if (end !== null && get(0, 0) === 0) output.events.push({ end, code: get(1, 0) });
                break;
            case 34: {
                let local = timestamp(get(5, 134));
                if (local !== null && end !== null) {
                    let delta = (local - end) / 1000;
                    if (Math.abs(delta) <= 64800 && delta % 60 === 0) output.wallTime = { end, offset: delta };
                }
                break;
            }
            case 225:
                output.sets.push({ start: timestamp(get(6, 134)), end: timestamp(get(254, 134)) || end,
                    code: get(5, 2), metrics: measures(set), categories: collection(7), subtypes: collection(8) });
                break;
        }
        if (output.records.length > 80000 || output.sessions.length + output.laps.length +
            output.sets.length + output.events.length > 12000) throw new Error("Training field limit");
    }
    exports.readFitMessages(bytes, {
        messageNumbers: [0, 18, 19, 20, 21, 34, 225], maxInputBytes: 8 * 1024 * 1024, onMessage: consume
    });
    if (!output.activityFile && output.sessions.length === 0) throw new Error("Not an activity");
    return JSON.stringify(output);
}
