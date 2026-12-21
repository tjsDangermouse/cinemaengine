#include "json_writer.h"

#include <cmath>
#include <cstdio>

void JsonWriter::sep() {
    if (needComma_) out_ += ',';
    needComma_ = false;
}

void JsonWriter::key(const char* k) {
    sep();
    if (k) {
        escape(out_, k);
        out_ += ':';
    }
}

JsonWriter& JsonWriter::beginObject() {
    sep();
    out_ += '{';
    return *this;
}

JsonWriter& JsonWriter::beginObjectIn(const char* k) {
    key(k);
    out_ += '{';
    needComma_ = false;
    return *this;
}

JsonWriter& JsonWriter::endObject() {
    out_ += '}';
    needComma_ = true;
    return *this;
}

JsonWriter& JsonWriter::beginArray(const char* k) {
    key(k);
    out_ += '[';
    needComma_ = false;
    return *this;
}

JsonWriter& JsonWriter::endArray() {
    out_ += ']';
    needComma_ = true;
    return *this;
}

JsonWriter& JsonWriter::kv(const char* k, const std::string& v) {
    key(k);
    escape(out_, v);
    needComma_ = true;
    return *this;
}

JsonWriter& JsonWriter::kv(const char* k, const char* v) {
    if (!v) return kvNull(k);
    return kv(k, std::string(v));
}

JsonWriter& JsonWriter::kv(const char* k, int64_t v) {
    key(k);
    out_ += std::to_string(v);
    needComma_ = true;
    return *this;
}

JsonWriter& JsonWriter::kv(const char* k, double v) {
    key(k);
    if (std::isfinite(v)) {
        char buf[64];
        snprintf(buf, sizeof(buf), "%.6g", v);
        out_ += buf;
    } else {
        out_ += "null";
    }
    needComma_ = true;
    return *this;
}

JsonWriter& JsonWriter::kv(const char* k, bool v) {
    key(k);
    out_ += v ? "true" : "false";
    needComma_ = true;
    return *this;
}

JsonWriter& JsonWriter::kvNull(const char* k) {
    key(k);
    out_ += "null";
    needComma_ = true;
    return *this;
}

void JsonWriter::escape(std::string& out, const std::string& s) {
    out += '"';
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    out += '"';
}

JsonWriter& JsonWriter::kvRaw(const char* k, const std::string& json) {
    key(k);
    out_ += json.empty() ? "null" : json;
    needComma_ = true;
    return *this;
}
