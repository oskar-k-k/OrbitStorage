package com.orbitstorage.quota;

import java.time.*;
import java.util.*;
import com.orbitstorage.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable admission accounting: charge the entire object before opening S3. */
@Service
public class DownloadBudgetService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final long globalDaily;
    private final long globalMonthly;
    public DownloadBudgetService(JdbcTemplate db, TransactionTemplate tx,
            @Value("${orbit.global-daily-download-bytes:10737418240}") long globalDaily,
            @Value("${orbit.global-monthly-download-bytes:107374182400}") long globalMonthly) {
        if (globalDaily <= 0 || globalMonthly <= 0) throw new IllegalArgumentException("Download budgets must be positive");
        this.db=db; this.tx=tx; this.globalDaily=globalDaily; this.globalMonthly=globalMonthly;
    }
    public void admit(UUID project, long size) {
        if (size <= 0) throw new ApiException(409,"Invalid download size");
        tx.executeWithoutResult(status -> {
            // Same lock order as storage reservations; serializes all replicas.
            db.queryForObject("SELECT id FROM capacity_lock WHERE id=1 FOR UPDATE",Integer.class);
            var p=db.queryForMap("SELECT daily_download_bytes,monthly_download_bytes FROM projects WHERE id=? FOR UPDATE",project);
            LocalDate day=today(), month=day.withDayOfMonth(1), nextMonth=month.plusMonths(1);
            long daily=used(project,day,day.plusDays(1)), monthly=used(project,month,nextMonth);
            long allDaily=used(null,day,day.plusDays(1)), allMonthly=used(null,month,nextMonth);
            // Check the longer reset first when both budgets are exhausted.
            if (size > ((Number)p.get("monthly_download_bytes")).longValue()-monthly || size > globalMonthly-allMonthly)
                throw new ApiException(429,"Monthly download budget exceeded",retryAfter(nextMonth));
            if (size > ((Number)p.get("daily_download_bytes")).longValue()-daily || size > globalDaily-allDaily)
                throw new ApiException(429,"Daily download budget exceeded",retryAfter(day.plusDays(1)));
            db.update("INSERT INTO download_days(project_id,day,admitted_bytes) VALUES (?,?,?) ON CONFLICT (project_id,day) DO UPDATE SET admitted_bytes=download_days.admitted_bytes+EXCLUDED.admitted_bytes",project,day,size);
        });
    }
    private LocalDate today() {
        return db.queryForObject("SELECT (now() AT TIME ZONE 'UTC')::date",LocalDate.class);
    }
    private long used(UUID project, LocalDate from, LocalDate until) {
        return project==null
            ? db.queryForObject("SELECT coalesce(sum(admitted_bytes),0) FROM download_days WHERE day>=? AND day<?",Long.class,from,until)
            : db.queryForObject("SELECT coalesce(sum(admitted_bytes),0) FROM download_days WHERE project_id=? AND day>=? AND day<?",Long.class,project,from,until);
    }
    private long retryAfter(LocalDate date) {
        return Math.max(1,Duration.between(Instant.now(),date.atStartOfDay(ZoneOffset.UTC)).toSeconds()+1);
    }
    public Map<String,Object> usage(UUID project) {
        LocalDate day=today(),month=day.withDayOfMonth(1);
        return Map.of("dailyAdmittedBytes",used(project,day,day.plusDays(1)),
            "monthlyAdmittedBytes",used(project,month,month.plusMonths(1)),
            "dailyResetsAt",day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(),
            "monthlyResetsAt",month.plusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant(),
            "accounting","full-object admission; failed or interrupted transfers are not refunded");
    }
    public Map<String,Object> globalUsage() {
        var result=new LinkedHashMap<String,Object>(usage(null));
        result.put("dailyLimitBytes",globalDaily); result.put("monthlyLimitBytes",globalMonthly);
        return result;
    }
}
