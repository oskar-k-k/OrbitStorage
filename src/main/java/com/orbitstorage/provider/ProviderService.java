package com.orbitstorage.provider;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import jakarta.annotation.PreDestroy;
import jakarta.validation.constraints.*;
import tools.jackson.databind.ObjectMapper;
import com.orbitstorage.auth.Crypto;
import com.orbitstorage.common.ApiException;
import com.orbitstorage.config.OrbitConfig;
import com.orbitstorage.provider.api.StorageProvider;
import com.orbitstorage.provider.local.LocalStorageProvider;
import com.orbitstorage.provider.s3.S3StorageProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ProviderService {
    public record S3Config(String endpoint, @NotBlank String region, @NotBlank String bucket,
        @NotBlank String accessKey, @NotBlank String secretKey, boolean pathStyle) {}
    public record CreateProvider(@NotBlank @Size(max=120) String name, @Pattern(regexp="LOCAL|S3") @NotNull String kind,
        @Min(0) long minimumBillableBytes, @jakarta.validation.Valid S3Config s3) {}
    private final JdbcTemplate db;
    private final Crypto crypto;
    private final OrbitConfig config;
    private final ObjectMapper json;
    private final Map<UUID, StorageProvider> adapters = new ConcurrentHashMap<>();
    public ProviderService(JdbcTemplate db, Crypto crypto, OrbitConfig config, ObjectMapper json) {
        this.db=db; this.crypto=crypto; this.config=config; this.json=json;
    }
    public Map<String,Object> create(CreateProvider request) {
        if (request.kind().equals("S3") && request.s3() == null) throw new ApiException(400, "S3 configuration required");
        if (request.s3() != null && request.s3().endpoint() != null && !request.s3().endpoint().isBlank()) {
            var uri = java.net.URI.create(request.s3().endpoint());
            if (uri.getHost() == null || !java.util.Set.of("http","https").contains(uri.getScheme()) || uri.getUserInfo()!=null || uri.getQuery()!=null)
                throw new ApiException(400, "Invalid S3 endpoint");
        }
        long minimum=minimumFor(request.kind(),request.s3(),request.minimumBillableBytes());
        UUID id = UUID.randomUUID();
        String encrypted = crypto.encrypt(request.kind().equals("LOCAL") ? "{}" : json.writeValueAsString(request.s3()));
        db.update("INSERT INTO providers(id,name,kind,encrypted_config,minimum_billable_bytes) VALUES (?,?,?,?,?)", id, request.name(), request.kind(), encrypted, minimum);
        return Map.of("id",id,"name",request.name(),"kind",request.kind(),"minimumBillableBytes",minimum);
    }
    public record UpdateBilling(@NotNull @Min(0) Long minimumBillableBytes) {}
    private long minimumFor(String kind,S3Config s3,long requested) {
        // Hetzner documents a 64 kB minimum, i.e. 64,000 decimal bytes.
        if (kind.equals("S3") && s3!=null && s3.endpoint()!=null) {
            String host=java.net.URI.create(s3.endpoint()).getHost();
            if (host!=null && host.toLowerCase(java.util.Locale.ROOT).endsWith(".your-objectstorage.com")) return Math.max(64000,requested);
        }
        return requested;
    }
    @org.springframework.transaction.annotation.Transactional
    public Map<String,Object> updateBilling(UUID id,UpdateBilling request) {
        db.queryForObject("SELECT id FROM capacity_lock WHERE id=1 FOR UPDATE",Integer.class);
        var rows=db.queryForList("SELECT kind,encrypted_config FROM providers WHERE id=? FOR UPDATE",id);
        if (rows.isEmpty()) throw new ApiException(404,"Storage target not found");
        if (db.queryForObject("SELECT count(*) FROM files WHERE provider_id=? AND status IN ('UPLOADING','CLEANUP')",Long.class,id)>0)
            throw new ApiException(409,"Wait for active uploads and cleanup before changing billing accounting");
        var row=rows.getFirst();
        S3Config s3=row.get("kind").equals("S3") ? json.readValue(crypto.decrypt((String)row.get("encrypted_config")),S3Config.class) : null;
        long minimum=minimumFor((String)row.get("kind"),s3,request.minimumBillableBytes());
        db.update("UPDATE providers SET minimum_billable_bytes=? WHERE id=?",minimum,id);
        int count=db.update("UPDATE files SET billable_size=greatest(actual_size,?) WHERE provider_id=?",minimum,id);
        db.update("UPDATE projects p SET billable_bytes=coalesce((SELECT sum(f.billable_size) FROM files f WHERE f.project_id=p.id AND f.status IN ('READY','MISSING','DELETING')),0),reserved_bytes=coalesce((SELECT sum(f.billable_size) FROM files f WHERE f.project_id=p.id AND f.status IN ('UPLOADING','CLEANUP')),0) WHERE p.provider_id=?",id);
        return Map.of("id",id,"minimumBillableBytes",minimum,"recalculatedFiles",count);
    }
    public StorageProvider get(UUID id) {
        return adapters.computeIfAbsent(id, providerId -> {
            var rows = db.queryForList("SELECT kind, encrypted_config FROM providers WHERE id=?", providerId);
            if (rows.isEmpty()) throw new ApiException(404, "Provider not found");
            var row = rows.getFirst();
            try {
                if (row.get("kind").equals("LOCAL")) return new LocalStorageProvider(config.localRoot.resolve(providerId.toString()));
                return new S3StorageProvider(json.readValue(crypto.decrypt((String)row.get("encrypted_config")), S3Config.class));
            } catch (Exception ex) { throw new ApiException(503, "Provider initialization failed"); }
        });
    }
    public java.util.List<Map<String,Object>> list() {
        return db.queryForList("SELECT id,name,kind,minimum_billable_bytes,available,last_reconciled FROM providers ORDER BY name");
    }
    @PreDestroy public void close() { adapters.values().forEach(StorageProvider::close); }
    public java.util.List<Map<String,Object>> storageTargets() {
        var rows = db.queryForList("SELECT id,name,kind,minimum_billable_bytes,available,last_reconciled,encrypted_config FROM providers ORDER BY name,id");
        for(var row:rows) {
            String encrypted=(String)row.remove("encrypted_config");
            if(row.get("kind").equals("S3")) {
                try {
                    var s3=json.readValue(crypto.decrypt(encrypted), S3Config.class);
                    row.put("bucket",s3.bucket()); row.put("region",s3.region()); row.put("endpoint",s3.endpoint());
                } catch(Exception ex) { throw new ApiException(503,"Storage configuration could not be read"); }
            }
        }
        return rows;
    }
}
