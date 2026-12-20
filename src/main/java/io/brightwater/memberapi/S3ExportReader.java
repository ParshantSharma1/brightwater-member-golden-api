package io.brightwater.memberapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

@Component
public class S3ExportReader {
    private final S3Client s3Client;
    private final ObjectMapper objectMapper;
    private final String bucket;
    private final List<String> memberKeys;
    private final String claimsKey;
    private final String metadataKey;

    public S3ExportReader(
            S3Client s3Client,
            ObjectMapper objectMapper,
            @Value("${app.s3.bucket:}") String bucket,
            @Value("${app.s3.member-keys:members_page_1.json,members_page_2.json,members_page_3.json,members_page_4.json,members_page_5.json}") String memberKeys,
            @Value("${app.s3.claims-key:recent_claims.json}") String claimsKey,
            @Value("${app.s3.metadata-key:metadata.json}") String metadataKey) {
        this.s3Client = s3Client;
        this.objectMapper = objectMapper;
        this.bucket = bucket;
        this.memberKeys = splitKeys(memberKeys);
        this.claimsKey = claimsKey;
        this.metadataKey = metadataKey;
    }

    public ExportSet read() throws IOException {
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalStateException("S3 bucket is not configured");
        }
        List<SourceJson> members = new ArrayList<>();
        for (String key : memberKeys) {
            members.add(new SourceJson(key, readObject(key)));
        }
        return new ExportSet(members, new SourceJson(claimsKey, readObject(claimsKey)),
                new SourceJson(metadataKey, readObject(metadataKey)));
    }

    private JsonNode readObject(String key) throws IOException {
        GetObjectRequest request = GetObjectRequest.builder().bucket(bucket).key(key).build();
        ResponseBytes<GetObjectResponse> bytes = s3Client.getObjectAsBytes(request);
        return objectMapper.readTree(bytes.asByteArray());
    }

    private static List<String> splitKeys(String values) {
        return java.util.Arrays.stream(values.split(","))
                .map(String::trim).filter(value -> !value.isEmpty()).toList();
    }

    public record SourceJson(String key, JsonNode document) {}
    public record ExportSet(List<SourceJson> memberPages, SourceJson claims, SourceJson metadata) {}
}
