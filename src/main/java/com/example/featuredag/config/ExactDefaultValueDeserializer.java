package com.example.featuredag.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;

import java.io.IOException;

/**
 * 仅用于特征配置 {@code dft} 字段的反序列化：保留 JSON 浮点字面量的精确十进制表示，
 * 避免进入配置类型转换前经过 {@code double} 舍入导致精度丢失或溢出静默变为 Infinity；
 * 其余非 {@code dft} 属性继续沿用默认反序列化类型。
 */
public final class ExactDefaultValueDeserializer extends JsonDeserializer<Object> {
    @Override
    public Object deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (parser.currentToken() == JsonToken.VALUE_NUMBER_FLOAT) {
            return parser.getDecimalValue();
        }
        return context.readValue(parser, Object.class);
    }
}
