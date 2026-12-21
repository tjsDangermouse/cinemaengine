#pragma once
#include <cstdint>
#include <string>

// Minimal JSON builder for passing structured data across JNI.
class JsonWriter {
public:
    JsonWriter& beginObject();
    JsonWriter& endObject();
    JsonWriter& beginArray(const char* key = nullptr);
    JsonWriter& endArray();
    JsonWriter& beginObjectIn(const char* key);

    JsonWriter& kv(const char* key, const std::string& v);
    JsonWriter& kv(const char* key, const char* v);
    JsonWriter& kv(const char* key, int64_t v);
    JsonWriter& kv(const char* key, int v) { return kv(key, static_cast<int64_t>(v)); }
    JsonWriter& kv(const char* key, double v);
    JsonWriter& kv(const char* key, bool v);
    JsonWriter& kvNull(const char* key);
    JsonWriter& kvRaw(const char* key, const std::string& json);  // json must be a valid value

    const std::string& str() const { return out_; }

private:
    void sep();
    void key(const char* k);
    static void escape(std::string& out, const std::string& s);
    std::string out_;
    bool needComma_ = false;
};
