# Docker Redis + Spring Boot — Step-by-Step Build Guide

You build **one real service**, adding one Redis use case per step. Every step has: the problem, the code, and a **verify** block you actually run. Nothing is theoretical — if a step doesn't produce the output shown, stop and fix it before moving on.

**What you'll have at the end:** an order/market service backed by PostgreSQL, with Redis doing eight distinct jobs.

```
   STEP  USE CASE                          REDIS FEATURE       WHY IT'S REAL
   ────  ────────────────────────────────  ─────────────────   ───────────────────────
    1-2  project + containers              —                   the setup
     3   cache a slow lookup (manual)      String + TTL        90% of Redis usage
     4   cache with annotations            Spring Cache        how you'd really write it
     5   invalidate when data changes      DEL after commit    the part people get wrong
     6   rate-limit an API per user        Lua token bucket    stop one client DoSing you
     7   idempotent order submission       SET NX              double-click / retry storm
     8   one-pod-only scheduled job        distributed lock    3 pods, 1 nightly job
     9   live price push to browsers       Pub/Sub + SSE       fan-out across pods
    10   "top traded scrips today"         Sorted Set          a live leaderboard
    11   reliable background jobs          Streams             at-least-once work queue
    12   survive a Redis outage            error handler       cache ≠ hard dependency
    13   prove it in CI                    Testcontainers      tests that mean something
```

Prerequisites: Java 21, Maven, Docker (or Podman — every command works with `podman` substituted), and `curl`.

---

# Step 1 — Containers

`compose.yaml` in your project root:

```yaml
name: trade-lab

services:
  postgres:
    image: postgres:16-alpine
    container_name: lab-postgres
    environment:
      POSTGRES_DB: tradelab
      POSTGRES_USER: lab
      POSTGRES_PASSWORD: lab
    ports: ["5432:5432"]
    volumes: ["pgdata:/var/lib/postgresql/data"]
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U lab -d tradelab"]
      interval: 5s
      retries: 10

  redis:
    image: redis:7.4-alpine
    container_name: lab-redis
    command: >
      redis-server
        --requirepass devpass
        --maxmemory 256mb
        --maxmemory-policy allkeys-lru
        --appendonly yes
        --notify-keyspace-events Ex
        --slowlog-log-slower-than 10000
    environment:
      REDISCLI_AUTH: devpass
    ports: ["6379:6379"]
    volumes: ["redisdata:/data"]
    mem_limit: 512m
    healthcheck:
      test: ["CMD-SHELL", "redis-cli ping | grep -q PONG"]
      interval: 5s
      retries: 5

  redisinsight:
    image: redis/redisinsight:latest
    container_name: lab-insight
    ports: ["5540:5540"]
    volumes: ["insightdata:/data"]

volumes:
  pgdata:
  redisdata:
  insightdata:
```

```bash
docker compose up -d
docker compose ps          # both must say (healthy)
```

**Verify:**
```bash
docker exec -it lab-redis redis-cli ping           # PONG
docker exec -it lab-postgres psql -U lab -d tradelab -c "select 1"
```

Set up a shortcut you'll use constantly:
```bash
alias rcli='docker exec -it lab-redis redis-cli'   # podman exec -it ... for Podman
```

Open RedisInsight at `http://localhost:5540` and connect to host **`redis`**, port `6379`, password `devpass`. (Not `localhost` — RedisInsight is itself a container.)

---

# Step 2 — The Spring Boot service

## 2.1 `pom.xml` dependencies

```xml
<properties>
  <java.version>21</java.version>
</properties>

<dependencies>
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-web</artifactId>
  </dependency>
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-jpa</artifactId>
  </dependency>
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis</artifactId>
  </dependency>
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
  </dependency>
  <dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
  </dependency>
  <dependency>
    <groupId>org.projectlombok</groupId>
    <artifactId>lombok</artifactId>
    <optional>true</optional>
  </dependency>
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-test</artifactId>
    <scope>test</scope>
  </dependency>
  <dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>junit-jupiter</artifactId>
    <scope>test</scope>
  </dependency>
  <dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>postgresql</artifactId>
    <scope>test</scope>
  </dependency>
</dependencies>
```

## 2.2 `application.properties`

`src/main/resources/application.properties`:

```properties
spring.application.name=trade-service

# ---------- PostgreSQL ----------
spring.datasource.url=jdbc:postgresql://localhost:5432/tradelab
spring.datasource.username=lab
spring.datasource.password=lab

spring.jpa.hibernate.ddl-auto=none
spring.jpa.open-in-view=false

# runs schema.sql + data.sql on startup
spring.sql.init.mode=always

# ---------- Redis ----------
# The Boot 3.x prefix is spring.data.redis. The old spring.redis.* is
# SILENTLY IGNORED - no warning, no error, you just connect to localhost:6379
# with no password and wonder why.
spring.data.redis.host=localhost
spring.data.redis.port=6379
spring.data.redis.password=devpass
spring.data.redis.timeout=2s
spring.data.redis.connect-timeout=1s

spring.data.redis.lettuce.pool.enabled=true
spring.data.redis.lettuce.pool.max-active=16
spring.data.redis.lettuce.pool.max-idle=8
spring.data.redis.lettuce.pool.min-idle=2
spring.data.redis.lettuce.pool.max-wait=500ms

# exposes cache.gets{result=hit|miss} to actuator
spring.cache.redis.enable-statistics=true

# ---------- actuator ----------
management.endpoints.web.exposure.include=health,metrics,caches
management.endpoint.health.show-details=always

logging.level.com.example.tradelab=DEBUG
```

**Four things about `.properties` that bite people:**

```
   1. DURATIONS NEED UNITS
      spring.data.redis.timeout=2s      2 seconds
      spring.data.redis.timeout=2000    2000 MILLISECONDS (the default unit)
      Both are valid, so a missing unit fails silently, never loudly.

   2. NO INDENTATION MEANS NO STRUCTURE ERRORS
      This is the practical advantage over YAML - a mis-indented key in YAML
      lands in the wrong branch and is ignored without complaint.

   3. LISTS ARE COMMA-SEPARATED
      spring.data.redis.cluster.nodes=h1:6379,h2:6379,h3:6379

   4. USE PLACEHOLDERS FOR ANYTHING ENVIRONMENT-SPECIFIC
      spring.data.redis.host=${REDIS_HOST:localhost}
      spring.data.redis.password=${REDIS_PASSWORD:devpass}
      Syntax is ${NAME:default} - the value after the colon is the fallback.
```

**Per-environment files.** Keep the shared settings in `application.properties` and override per profile:

```properties
# application.properties
spring.profiles.active=local
```
```properties
# application-local.properties  - your laptop
spring.data.redis.host=localhost
spring.data.redis.password=devpass
logging.level.com.example.tradelab=DEBUG
```
```properties
# application-docker.properties  - running INSIDE the compose network
spring.data.redis.host=redis
spring.datasource.url=jdbc:postgresql://postgres:5432/tradelab
```

Select one with `--spring.profiles.active=docker`, or `SPRING_PROFILES_ACTIVE=docker`.

**Overriding from the environment** (how you'd configure a container): uppercase the key and replace every `.` and `-` with `_`.

```
   spring.data.redis.host              ->  SPRING_DATA_REDIS_HOST
   spring.data.redis.password          ->  SPRING_DATA_REDIS_PASSWORD
   spring.data.redis.lettuce.pool.max-active -> SPRING_DATA_REDIS_LETTUCE_POOL_MAX_ACTIVE
```
```yaml
  order-service:
    build: .
    environment:
      SPRING_PROFILES_ACTIVE: docker
      SPRING_DATA_REDIS_HOST: redis
      SPRING_DATA_REDIS_PASSWORD: devpass
```

Environment variables beat file values, so the same image works in every environment without a rebuild. Never commit a real password to `application.properties`.

## 2.3 Schema and seed data

`src/main/resources/schema.sql`:
```sql
CREATE TABLE IF NOT EXISTS scrip (
  code        VARCHAR(20) PRIMARY KEY,
  name        VARCHAR(120)   NOT NULL,
  sector      VARCHAR(60)    NOT NULL,
  last_price  NUMERIC(12,2)  NOT NULL,
  updated_at  TIMESTAMP      NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS trade_order (
  id           BIGSERIAL PRIMARY KEY,
  client_id    VARCHAR(40)   NOT NULL,
  scrip_code   VARCHAR(20)   NOT NULL REFERENCES scrip(code),
  side         VARCHAR(4)    NOT NULL,
  qty          INTEGER       NOT NULL,
  price        NUMERIC(12,2) NOT NULL,
  status       VARCHAR(20)   NOT NULL,
  idem_key     VARCHAR(80),
  created_at   TIMESTAMP     NOT NULL DEFAULT now(),
  CONSTRAINT uq_order_idem UNIQUE (client_id, idem_key)   -- the real safety net (Step 7)
);
```

`src/main/resources/data.sql`:
```sql
INSERT INTO scrip (code, name, sector, last_price) VALUES
  ('BEXIMCO',    'Beximco Limited',        'Textile',  118.40),
  ('GP',         'Grameenphone Ltd',       'Telecom',  240.00),
  ('SQURPHARMA', 'Square Pharmaceuticals', 'Pharma',   210.50),
  ('BATBC',      'British American Tobacco','Tobacco', 510.00)
ON CONFLICT (code) DO NOTHING;
```

## 2.4 Domain, repository, and a deliberately slow query

The slow query is a teaching device: `pg_sleep(0.3)` simulates a query that joins six tables. It makes the value of caching visible in milliseconds instead of imaginary.

```java
@Entity @Table(name = "scrip")
@Getter @Setter @NoArgsConstructor
public class Scrip {
    @Id private String code;
    private String name;
    private String sector;
    @Column(name = "last_price") private BigDecimal lastPrice;
    @Column(name = "updated_at") private LocalDateTime updatedAt;
}

public record ScripDto(String code, String name, String sector,
                       BigDecimal lastPrice, LocalDateTime updatedAt)
        implements Serializable {
    public static ScripDto from(Scrip s) {
        return new ScripDto(s.getCode(), s.getName(), s.getSector(),
                            s.getLastPrice(), s.getUpdatedAt());
    }
}

public interface ScripRepository extends JpaRepository<Scrip, String> {

    /** Simulates an expensive multi-join query. */
    @Query(value = "SELECT s.* FROM scrip s, pg_sleep(0.3) WHERE s.code = :code",
           nativeQuery = true)
    Optional<Scrip> findByCodeSlow(@Param("code") String code);

    @Modifying
    @Query("update Scrip s set s.lastPrice = :px, s.updatedAt = current_timestamp where s.code = :code")
    int updatePrice(@Param("code") String code, @Param("px") BigDecimal px);
}
```

> **Never cache a JPA entity.** Cache a DTO. A serialized entity with lazy associations throws `LazyInitializationException` when it comes back out of Redis — far from where you caused it. `ScripDto` exists for exactly this reason.

## 2.5 Redis configuration (do this once, correctly)

The default serializer writes binary keys like `\xac\xed\x00\x05t\x00...` — unreadable in `redis-cli`, unusable from any non-Java client. Fix it before you write a single cache entry.

```java
@Configuration
public class RedisConfig {

    @Bean
    public ObjectMapper redisObjectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())               // LocalDateTime support
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .setSerializationInclusion(JsonInclude.Include.NON_NULL)
                .activateDefaultTyping(BasicPolymorphicTypeValidator.builder()
                                .allowIfSubType(Object.class).build(),
                        ObjectMapper.DefaultTyping.NON_FINAL,
                        JsonTypeInfo.As.PROPERTY);
    }

    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory cf,
                                                       ObjectMapper redisObjectMapper) {
        var json = new GenericJackson2JsonRedisSerializer(redisObjectMapper);
        var t = new RedisTemplate<String, Object>();
        t.setConnectionFactory(cf);
        t.setKeySerializer(RedisSerializer.string());
        t.setHashKeySerializer(RedisSerializer.string());
        t.setValueSerializer(json);
        t.setHashValueSerializer(json);
        t.afterPropertiesSet();
        return t;
    }
    // StringRedisTemplate is auto-configured — use it for counters, locks, Lua.
}
```

## 2.6 Smoke test

```java
@Component
@RequiredArgsConstructor
@Slf4j
public class RedisSmokeTest implements ApplicationRunner {
    private final StringRedisTemplate redis;

    @Override public void run(ApplicationArguments args) {
        redis.opsForValue().set("boot:ping", "ok", Duration.ofMinutes(1));
        log.info("Redis round-trip: {}", redis.opsForValue().get("boot:ping"));
    }
}
```

**Verify:**
```bash
./mvnw spring-boot:run
# log line:  Redis round-trip: ok

rcli GET boot:ping     # "ok"
rcli TTL boot:ping     # ~55
```

Seeing a value your Java code wrote appear in `redis-cli` is the moment the two halves connect. If this fails, nothing after it will work — fix it here.

---

# Step 3 — Use case: cache a slow lookup (by hand)

**The real problem.** Your scrip-detail endpoint runs a 300 ms query. During market open, 2,000 users request the same handful of scrips every second. PostgreSQL does identical work thousands of times per second.

Write the cache-aside pattern manually first. Annotations come next — but if you learn them first you won't know what they're doing.

```java
@Service
@RequiredArgsConstructor
@Slf4j
public class ScripQueryService {

    private final ScripRepository repo;
    private final RedisTemplate<String, Object> redis;

    private static final Duration TTL = Duration.ofMinutes(10);
    private static final String NULL_MARKER = "__NULL__";

    private String key(String code) { return "trade:scrip:v1:" + code; }

    public ScripDto findByCode(String code) {
        String k = key(code);

        Object cached = redis.opsForValue().get(k);
        if (cached != null) {
            log.debug("cache HIT  {}", k);
            return NULL_MARKER.equals(cached) ? null : (ScripDto) cached;
        }

        log.debug("cache MISS {} -> hitting Postgres", k);
        ScripDto dto = repo.findByCodeSlow(code).map(ScripDto::from).orElse(null);

        if (dto == null) {
            // cache the miss BRIEFLY: stops /scrip/GARBAGE-123 from hammering the DB
            redis.opsForValue().set(k, NULL_MARKER, Duration.ofSeconds(30));
        } else {
            redis.opsForValue().set(k, dto, jitter(TTL));
        }
        return dto;
    }

    /** ±10% so 10,000 keys written together don't all expire in the same millisecond. */
    private Duration jitter(Duration base) {
        long ms = base.toMillis();
        return Duration.ofMillis(ms + ThreadLocalRandom.current().nextLong(ms / 10));
    }
}
```

```java
@RestController
@RequestMapping("/api/scrips")
@RequiredArgsConstructor
public class ScripController {
    private final ScripQueryService service;

    @GetMapping("/{code}")
    public ResponseEntity<ScripDto> get(@PathVariable String code) {
        ScripDto dto = service.findByCode(code.toUpperCase());
        return dto == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(dto);
    }
}
```

**Verify — and actually look at the numbers:**
```bash
# first call: MISS, ~300ms
curl -s -o /dev/null -w "%{time_total}s\n" localhost:8080/api/scrips/GP
# 0.312s

# second call: HIT, ~3ms
curl -s -o /dev/null -w "%{time_total}s\n" localhost:8080/api/scrips/GP
# 0.004s          ← ~75× faster

rcli GET  trade:scrip:v1:GP        # readable JSON, thanks to Step 2.5
rcli TTL  trade:scrip:v1:GP        # ~600, with jitter

# the penetration guard
curl -s -o /dev/null -w "%{http_code}\n" localhost:8080/api/scrips/NOSUCHTHING   # 404
rcli GET  trade:scrip:v1:NOSUCHTHING   # "__NULL__"
rcli TTL  trade:scrip:v1:NOSUCHTHING   # ~30 — short, so a real listing appears quickly
```

**What you just built and why each line is there:**

```
   TTL 10 min          bounded staleness. Even if invalidation fails, it self-heals.
   jitter ±10%         prevents a mass simultaneous expiry (cache avalanche).
   null marker 30s     prevents cache penetration — junk IDs can't reach Postgres.
   key prefix "v1:"    change to v2: and every old entry is orphaned = instant flush
                       when your DTO shape changes.
```

---

# Step 4 — The same thing with Spring Cache (how you'd really write it)

Step 3's code is correct but you don't want to write it in fifty services. The cache abstraction does it declaratively.

```java
@Configuration
@EnableCaching
public class CacheConfig {

    public static final String SCRIP_CACHE = "scrip";
    public static final String ORDER_CACHE = "orderView";

    @Bean
    public RedisCacheManager cacheManager(RedisConnectionFactory cf, ObjectMapper redisObjectMapper) {

        RedisCacheConfiguration base = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofMinutes(10))
                .computePrefixWith(name -> "trade:cache:v1:" + name + ":")
                .serializeKeysWith(SerializationPair.fromSerializer(RedisSerializer.string()))
                .serializeValuesWith(SerializationPair.fromSerializer(
                        new GenericJackson2JsonRedisSerializer(redisObjectMapper)));

        return RedisCacheManager.builder(cf)
                .cacheDefaults(base)
                .withCacheConfiguration(SCRIP_CACHE, base.entryTtl(Duration.ofMinutes(30)))
                .withCacheConfiguration(ORDER_CACHE, base.entryTtl(Duration.ofSeconds(30)))
                .transactionAware()      // only write to the cache AFTER the tx commits
                .build();
    }
}
```

```java
@Service
@RequiredArgsConstructor
public class ScripService {

    private final ScripRepository repo;

    @Cacheable(cacheNames = SCRIP_CACHE, key = "#code", sync = true)
    public ScripDto get(String code) {
        return repo.findByCodeSlow(code).map(ScripDto::from).orElse(null);
    }
}
```

**Verify:**
```bash
curl -s -o /dev/null -w "%{time_total}s\n" localhost:8080/api/scrips/v2/BEXIMCO   # ~0.31s
curl -s -o /dev/null -w "%{time_total}s\n" localhost:8080/api/scrips/v2/BEXIMCO   # ~0.004s

rcli KEYS 'trade:cache:v1:*'          # fine on a dev box with 20 keys. NEVER in prod.
# 1) "trade:cache:v1:scrip:BEXIMCO"

curl -s localhost:8080/actuator/metrics/cache.gets | jq '.availableTags'
# result: ["hit","miss"] — your hit ratio, live
```

**The four traps in this API — every one has bitten someone in production:**

```
   1. SELF-INVOCATION
      @Cacheable is a PROXY. A call from another method of the SAME bean
      bypasses it entirely — the cache is silently never used.

         public ScripDto a() { return this.get(code); }   ✗ no caching
         → split the beans, or self-inject.

   2. sync = true IS PER-JVM ONLY
      It de-duplicates concurrent loads inside ONE application instance.
      With 6 pods you still get 6 simultaneous DB queries on a cold key.
      A truly hot key needs a distributed lock (Step 8) or logical expiry.

   3. NULL VALUES
      Default config caches nulls. disableCachingNullValues() turns every
      miss into a DB hit forever — cache penetration, reintroduced.
      Keep nulls cached, keep the TTL short.

   4. transactionAware()
      Without it, a rolled-back transaction can leave the cache holding
      data that never existed in the database.
```

---

# Step 5 — Use case: invalidate when the data changes

**The real problem.** An admin corrects a scrip's sector. Your cache serves the old value for the next 30 minutes. Users file bugs.

The rule set, in order of importance:

```
   1. DELETE the key, don't UPDATE it.
      Two pods writing the cache can land out of order — the OLDER value wins
      and stays. Deleting is order-independent: gone is gone, and the next
      reader repopulates from the source of truth.

   2. DELETE AFTER COMMIT, never inside the transaction.
      Delete inside → the tx rolls back → but a concurrent reader already
      refilled the cache from uncommitted state. Now the cache holds a value
      that never existed.

   3. Keep the TTL anyway.
      It's the backstop for the day your invalidation logic has a bug.
```

```java
public record PriceChangedEvent(String scripCode) {}

@Service
@RequiredArgsConstructor
public class ScripAdminService {

    private final ScripRepository repo;
    private final ApplicationEventPublisher events;

    @Transactional
    public void updatePrice(String code, BigDecimal newPrice) {
        int rows = repo.updatePrice(code, newPrice);
        if (rows == 0) throw new NoSuchElementException("no scrip " + code);
        events.publishEvent(new PriceChangedEvent(code));   // fires only if we commit
    }
}

@Component
@RequiredArgsConstructor
@Slf4j
public class CacheInvalidationListener {

    private final CacheManager cacheManager;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onPriceChanged(PriceChangedEvent e) {
        Objects.requireNonNull(cacheManager.getCache(SCRIP_CACHE)).evict(e.scripCode());
        log.debug("evicted scrip cache for {}", e.scripCode());
    }
}
```

`@TransactionalEventListener(AFTER_COMMIT)` is the clean way to express rule 2 — Spring holds the event until the transaction actually commits, and drops it if it rolls back.

**Verify:**
```bash
curl -s localhost:8080/api/scrips/v2/GP | jq .lastPrice        # 240.00 (now cached)

curl -s -X PATCH "localhost:8080/api/admin/scrips/GP/price?value=245.75"

rcli GET trade:cache:v1:scrip:GP        # (nil)  ← evicted after commit
curl -s localhost:8080/api/scrips/v2/GP | jq .lastPrice        # 245.75 — refetched
```

**The race that remains** (worth knowing, because an interviewer will ask):

```
   Reader                                Writer
   ──────                                ──────
   t=0  cache MISS
   t=1  SELECT → reads the OLD price
                                         t=2  UPDATE + COMMIT
                                         t=3  evict  (nothing there to delete)
   t=4  writes the OLD price to cache    ← stale, and it will sit there
```

Fixes, cheapest first: (a) a short TTL — it self-corrects in ≤30 minutes, and for a price display that's usually acceptable; (b) delayed double-delete — evict again ~500 ms later; (c) CDC via Debezium on the WAL. Name all three, then say "in practice, a short TTL." That's the senior answer.

---

# Step 6 — Use case: rate-limit the API per client

**The real problem.** One broker's algo client starts polling your order-book endpoint 500 times per second. It's not malicious — someone left a loop running. Your service degrades for everyone else. You need a per-client ceiling that works across all pods.

A **token bucket**: each client has a bucket that refills at a fixed rate. A request costs a token. No tokens, no request.

```
   capacity 20, refill 5/second

   bucket: [●●●●●●●●●●●●●●●●●●●●]  20 tokens — a burst of 20 is allowed
   request → take 1              →  19
   ...20 rapid requests          →   0  → 429 Too Many Requests
   wait 2 seconds, +10 refilled  →  10  → allowed again
```

Read-check-write must be **atomic**, or two pods both read "1 token left" and both allow the request. Lua runs inside Redis's single thread, so nothing can interleave.

`src/main/resources/lua/rate_limit.lua`:
```lua
-- KEYS[1] = bucket key
-- ARGV[1] = capacity, ARGV[2] = refill/sec, ARGV[3] = now(ms), ARGV[4] = cost
local cap    = tonumber(ARGV[1])
local rate   = tonumber(ARGV[2])
local now    = tonumber(ARGV[3])
local cost   = tonumber(ARGV[4])

local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(bucket[1]) or cap
local ts     = tonumber(bucket[2]) or now

-- refill for the time that has passed, capped at capacity
tokens = math.min(cap, tokens + ((now - ts) / 1000) * rate)

local allowed = 0
if tokens >= cost then
  tokens  = tokens - cost
  allowed = 1
end

redis.call('HSET', KEYS[1], 'tokens', tokens, 'ts', now)
-- self-cleaning: an idle bucket disappears once it would be full again
redis.call('PEXPIRE', KEYS[1], math.ceil((cap / rate) * 2000))

return { allowed, math.floor(tokens) }
```

```java
@Configuration
public class LuaConfig {
    @Bean
    public RedisScript<List> rateLimitScript() {
        return RedisScript.of(new ClassPathResource("lua/rate_limit.lua"), List.class);
    }
}

@Service
@RequiredArgsConstructor
public class RateLimiter {

    private final StringRedisTemplate redis;
    private final RedisScript<List> rateLimitScript;

    public record Decision(boolean allowed, long remaining) {}

    public Decision check(String clientId, int capacity, int refillPerSec) {
        @SuppressWarnings("unchecked")
        List<Long> r = (List<Long>) redis.execute(
                rateLimitScript,
                List.of("trade:rl:" + clientId),
                String.valueOf(capacity),
                String.valueOf(refillPerSec),
                String.valueOf(System.currentTimeMillis()),
                "1");
        return new Decision(r.get(0) == 1L, r.get(1));
    }
}
```

Wire it as an interceptor so no controller has to remember it:

```java
@Component
@RequiredArgsConstructor
public class RateLimitInterceptor implements HandlerInterceptor {

    private final RateLimiter limiter;

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler)
            throws IOException {

        String clientId = Optional.ofNullable(req.getHeader("X-Client-Id")).orElse("anonymous");
        var d = limiter.check(clientId, 20, 5);

        res.setHeader("X-RateLimit-Remaining", String.valueOf(d.remaining()));
        if (!d.allowed()) {
            res.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            res.setContentType("application/json");
            res.getWriter().write("{\"error\":\"rate limit exceeded\"}");
            return false;
        }
        return true;
    }
}

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {
    private final RateLimitInterceptor rateLimitInterceptor;

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(rateLimitInterceptor).addPathPatterns("/api/**");
    }
}
```

**Verify:**
```bash
for i in $(seq 1 25); do
  curl -s -o /dev/null -w "%{http_code} " -H "X-Client-Id: broker-7" localhost:8080/api/scrips/v2/GP
done; echo
# 200 200 ... (20 of them) ... 429 429 429 429 429

rcli HGETALL trade:rl:broker-7        # tokens ~0, ts <epoch-ms>
rcli TTL     trade:rl:broker-7        # ~8 — self-expiring

sleep 3
curl -s -o /dev/null -w "%{http_code}\n" -H "X-Client-Id: broker-7" localhost:8080/api/scrips/v2/GP
# 200   ← refilled at 5/sec
```

**Design notes worth keeping:**
- The client sends `now` — never call `redis.call('TIME')` inside a script for a value you write; non-deterministic scripts break replication.
- `PEXPIRE` inside the script means idle buckets clean themselves up. Without it, one key per client, forever.
- Spring caches the script's SHA and uses `EVALSHA`, falling back to `EVAL` after a Redis restart. You never call `SCRIPT LOAD` yourself.
- Alternatives to the fixed window: a ZSET sliding-window log (exact, more memory) or a fixed window with `INCR`+`EXPIRE` (simplest, but bursty at window boundaries). Token bucket is O(1) memory and smooth — know all three.

---

# Step 7 — Use case: idempotent order submission

**The real problem.** A trader double-clicks Submit. Or the mobile app's request times out at the gateway and retries — but the first one *did* reach you. Either way, two identical orders hit the exchange. This is a money bug.

```
   WITHOUT idempotency                 WITH an idempotency key
   ──────────────────                  ───────────────────────
   click → POST /orders → order 1      click → POST (Idem: abc) → order 1
   click → POST /orders → order 2      click → POST (Idem: abc) → the SAME
   two orders on the exchange                                     order 1 returned
```

The client generates a UUID per user intent and sends it as a header. You use Redis for speed and a database unique constraint for correctness.

```java
@Service
@RequiredArgsConstructor
@Slf4j
public class OrderSubmitService {

    private final StringRedisTemplate redis;
    private final OrderRepository orderRepo;
    private final ObjectMapper mapper;

    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final Duration LEASE = Duration.ofMinutes(10);
    private static final Duration RESULT_TTL = Duration.ofHours(24);

    public OrderResponse submit(String clientId, String idemKey, OrderCommand cmd) {
        String key = "trade:idem:%s:%s".formatted(clientId, idemKey);

        Boolean first = redis.opsForValue().setIfAbsent(key, IN_PROGRESS, LEASE);

        if (!Boolean.TRUE.equals(first)) {
            String prior = redis.opsForValue().get(key);
            if (prior == null) {
                // the lease expired between our SETNX and GET — extremely rare
                throw new IllegalStateException("retry: idempotency record expired");
            }
            if (IN_PROGRESS.equals(prior)) {
                // the original request is still running — do NOT start a second one
                throw new DuplicateInFlightException("original request still processing");
            }
            log.info("idempotent replay for {}", key);
            return read(prior);                       // return the ORIGINAL response
        }

        try {
            OrderResponse resp = placeOrder(clientId, idemKey, cmd);
            redis.opsForValue().set(key, write(resp), RESULT_TTL);
            return resp;
        } catch (RuntimeException e) {
            redis.delete(key);                        // failed → let the client retry
            throw e;
        }
    }

    @Transactional
    protected OrderResponse placeOrder(String clientId, String idemKey, OrderCommand cmd) {
        var order = new TradeOrder();
        order.setClientId(clientId);
        order.setIdemKey(idemKey);
        order.setScripCode(cmd.scrip());
        order.setSide(cmd.side());
        order.setQty(cmd.qty());
        order.setPrice(cmd.price());
        order.setStatus("NEW");
        try {
            return OrderResponse.from(orderRepo.saveAndFlush(order));
        } catch (DataIntegrityViolationException dup) {
            // the DB unique constraint caught what Redis missed (e.g. Redis was wiped)
            return OrderResponse.from(orderRepo.findByClientIdAndIdemKey(clientId, idemKey)
                    .orElseThrow(() -> dup));
        }
    }

    private String write(OrderResponse r) { /* mapper.writeValueAsString */ }
    private OrderResponse read(String s)  { /* mapper.readValue */ }
}
```

```java
@PostMapping("/api/orders")
public ResponseEntity<OrderResponse> submit(
        @RequestHeader("X-Client-Id") String clientId,
        @RequestHeader("Idempotency-Key") String idemKey,
        @RequestBody @Valid OrderCommand cmd) {
    return ResponseEntity.ok(service.submit(clientId, idemKey, cmd));
}
```

**Verify:**
```bash
BODY='{"scrip":"GP","side":"BUY","qty":500,"price":240.00}'
H='-H "Content-Type: application/json" -H "X-Client-Id: broker-7" -H "Idempotency-Key: abc-123"'

curl -s -X POST localhost:8080/api/orders -H 'Content-Type: application/json' \
  -H 'X-Client-Id: broker-7' -H 'Idempotency-Key: abc-123' -d "$BODY" | jq .id
# 1

curl -s -X POST localhost:8080/api/orders -H 'Content-Type: application/json' \
  -H 'X-Client-Id: broker-7' -H 'Idempotency-Key: abc-123' -d "$BODY" | jq .id
# 1     ← the SAME order, not a new one

rcli GET trade:idem:broker-7:abc-123    # the stored original response
rcli TTL trade:idem:broker-7:abc-123    # ~86400

docker exec -it lab-postgres psql -U lab -d tradelab \
  -c "select count(*) from trade_order where idem_key='abc-123'"
# 1     ← exactly one row
```

**The architectural point:** Redis absorbs the retry storm at 0.1 ms, and the `UNIQUE (client_id, idem_key)` constraint is the thing that makes duplication *impossible* even if Redis is flushed. Use both. Redis for speed, the database for truth — that framing applies to every pattern in this guide.

---

# Step 8 — Use case: run a scheduled job on exactly one pod

**The real problem.** You run 3 pods for availability. `@Scheduled` fires in **all three**. Your end-of-day settlement runs three times: triple ledger entries, three emails to every client.

```
   02:00 — @Scheduled fires everywhere

   Pod A ──┐
   Pod B ──┼──► settlement runs 3×        ✗
   Pod C ──┘

   With a lock:

   Pod A ──► SET NX → OK    → runs        ✓
   Pod B ──► SET NX → nil   → skips
   Pod C ──► SET NX → nil   → skips
```

```java
@Component
@RequiredArgsConstructor
@Slf4j
public class RedisLock {

    private final StringRedisTemplate redis;

    /** Delete only if I still own it — otherwise I'd release someone else's lock. */
    private static final RedisScript<Long> UNLOCK = RedisScript.of(
            "if redis.call('GET', KEYS[1]) == ARGV[1] " +
            "then return redis.call('DEL', KEYS[1]) else return 0 end", Long.class);

    public Optional<String> tryLock(String key, Duration lease) {
        String token = UUID.randomUUID().toString();
        Boolean ok = redis.opsForValue().setIfAbsent(key, token, lease);
        return Boolean.TRUE.equals(ok) ? Optional.of(token) : Optional.empty();
    }

    public boolean unlock(String key, String token) {
        return Long.valueOf(1L).equals(redis.execute(UNLOCK, List.of(key), token));
    }

    public void runExclusively(String key, Duration lease, Runnable task) {
        Optional<String> token = tryLock(key, lease);
        if (token.isEmpty()) {
            log.info("lock {} held elsewhere — skipping", key);
            return;
        }
        try {
            task.run();
        } finally {
            unlock(key, token.get());
        }
    }
}

@Component
@RequiredArgsConstructor
@Slf4j
public class EodSettlementJob {

    private final RedisLock lock;
    private final SettlementService settlement;

    @Scheduled(cron = "0 0 2 * * MON-FRI", zone = "Asia/Dhaka")
    public void run() {
        lock.runExclusively("trade:lock:eod-settlement", Duration.ofMinutes(15), () -> {
            log.info("EOD settlement starting on this pod");
            settlement.settleAll();
        });
    }
}
```

**Verify — run two instances and watch one back off:**
```bash
./mvnw spring-boot:run -Dspring-boot.run.arguments=--server.port=8080 &
./mvnw spring-boot:run -Dspring-boot.run.arguments=--server.port=8081 &

# trigger manually on both
curl -X POST localhost:8080/api/admin/jobs/eod
curl -X POST localhost:8081/api/admin/jobs/eod

# one log says "EOD settlement starting", the other "lock ... held elsewhere — skipping"

rcli GET trade:lock:eod-settlement    # a uuid, while it runs
rcli TTL trade:lock:eod-settlement    # counting down from 900
```

**Say the limitations out loud — this is the part interviews probe:**

```
   1. LEASE EXPIRY ≠ WORK FINISHED
      Job takes 20 min, lease is 15 → a second pod starts while the first
      is still running, and neither knows.
      → lease > p99.9 runtime, or renew from a watchdog, or make the work
        idempotent, or use a fencing token the downstream resource checks.

   2. FAILOVER CAN LOSE THE LOCK
      Master accepts SET NX → dies before replicating → replica promoted
      → the lock isn't there. Two holders. Replication is ASYNCHRONOUS.

   CONCLUSION: a Redis lock is for EFFICIENCY, not CORRECTNESS.
   For money movements use the database: SELECT ... FOR UPDATE,
   pg_advisory_xact_lock(), a unique constraint, or @Version.
```

For production, Redisson's `RLock` gives you the watchdog (auto-renews a 30 s lease while held, releases on client death) without writing it yourself:
```java
RLock rl = redisson.getLock("trade:lock:eod-settlement");
if (rl.tryLock(0, 15, TimeUnit.MINUTES)) {          // waitTime 0 = fail fast
    try { settlement.settleAll(); }
    finally { if (rl.isHeldByCurrentThread()) rl.unlock(); }
}
```

---

# Step 9 — Use case: push live prices to browsers, across all pods

**The real problem.** A browser opens an SSE connection for live prices. It lands on pod B. A price tick arrives at pod A. Pod A's in-memory `Sinks.Many` only reaches clients connected to pod A — so that browser never sees the update.

```
   ✗ WITHOUT Pub/Sub                    ✓ WITH Pub/Sub
   ─────────────────                    ──────────────
   tick → Pod A → its own clients       tick → Pod A → PUBLISH ──┐
          Pod B → nothing                                        │
          Pod C → nothing                       ┌────────────────┤
                                                ▼      ▼         ▼
   browsers on B and C see nothing            Pod A  Pod B    Pod C
                                                │      │         │
                                              every connected browser
```

```java
@Configuration
public class PubSubConfig {

    public static final String TICK_TOPIC = "trade:ticks";

    @Bean
    public RedisMessageListenerContainer listenerContainer(RedisConnectionFactory cf,
                                                           TickSubscriber subscriber) {
        var c = new RedisMessageListenerContainer();
        c.setConnectionFactory(cf);
        c.addMessageListener(subscriber, new ChannelTopic(TICK_TOPIC));
        return c;
    }
}

@Component
@RequiredArgsConstructor
@Slf4j
public class TickBroadcaster {

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    /** Local fan-out sink — every pod has its own, fed by the Redis subscription. */
    private final Sinks.Many<String> sink =
            Sinks.many().multicast().onBackpressureBuffer(256, false);

    public void publish(TickDto tick) {          // called by whichever pod got the tick
        redis.convertAndSend(TICK_TOPIC, mapper.writeValueAsString(tick));
    }

    void emitLocal(String payload) {             // called by the subscriber below
        sink.tryEmitNext(payload);
    }

    public Flux<ServerSentEvent<String>> stream() {
        return sink.asFlux()
                .map(p -> ServerSentEvent.<String>builder().event("tick").data(p).build())
                .mergeWith(Flux.interval(Duration.ofSeconds(15))     // keep-alive
                        .map(i -> ServerSentEvent.<String>builder().comment("ka").build()));
    }
}

@Component
@RequiredArgsConstructor
public class TickSubscriber implements MessageListener {

    private final TickBroadcaster broadcaster;

    @Override
    public void onMessage(Message message, byte[] pattern) {
        // runs on a listener-container thread — NEVER block here
        broadcaster.emitLocal(new String(message.getBody(), StandardCharsets.UTF_8));
    }
}

@RestController
@RequiredArgsConstructor
public class TickController {

    private final TickBroadcaster broadcaster;

    @GetMapping(value = "/api/ticks/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream() { return broadcaster.stream(); }

    @PostMapping("/api/ticks")
    public void publish(@RequestBody TickDto tick) { broadcaster.publish(tick); }
}
```

**Verify — this is the satisfying one:**
```bash
# terminal 1 — subscribe on port 8080
curl -N localhost:8080/api/ticks/stream

# terminal 2 — subscribe on port 8081
curl -N localhost:8081/api/ticks/stream

# terminal 3 — publish to ONE pod only
curl -X POST localhost:8080/api/ticks -H 'Content-Type: application/json' \
     -d '{"scrip":"GP","price":241.25}'

# BOTH terminals print the event. That's the fan-out working.

rcli PUBSUB CHANNELS         # "trade:ticks"
rcli PUBSUB NUMSUB trade:ticks   # 2 — one subscription per pod
```

**Edge cases that matter in production:**
- Pub/Sub has **no persistence and no replay**. A pod that reconnects loses whatever was published during the gap — so the browser must be able to resync via a plain REST call on reconnect.
- Never block in `onMessage` — it runs on the listener container's threads. Hand off and return.
- A slow subscriber gets **killed** when its output buffer fills (`client-output-buffer-limit pubsub`).
- In Redis Cluster, plain `PUBLISH` is broadcast to every node; use sharded Pub/Sub (`SPUBLISH`) at scale.

---

# Step 10 — Use case: "top traded scrips today" leaderboard

**The real problem.** Your dashboard shows the top 10 scrips by turnover, updating live. Doing `SELECT scrip, SUM(qty*price) ... GROUP BY ... ORDER BY ... LIMIT 10` on every dashboard refresh, against a table taking thousands of inserts a second, is exactly the query that kills a database.

A sorted set keeps the ranking permanently sorted. Updating is O(log N), reading the top 10 is O(log N + 10).

```java
@Service
@RequiredArgsConstructor
public class TurnoverService {

    private final StringRedisTemplate redis;

    private String key() {
        return "trade:turnover:" + LocalDate.now(ZoneId.of("Asia/Dhaka"));
    }

    /** Called on every trade — atomic, no read-modify-write. */
    public void record(String scrip, BigDecimal turnover) {
        String k = key();
        redis.opsForZSet().incrementScore(k, scrip, turnover.doubleValue());
        redis.expire(k, Duration.ofDays(7));       // keep a week of daily boards
    }

    public List<LeaderRow> top(int n) {
        Set<ZSetOperations.TypedTuple<String>> rows =
                redis.opsForZSet().reverseRangeWithScores(key(), 0, n - 1);
        if (rows == null) return List.of();

        var out = new ArrayList<LeaderRow>();
        int rank = 1;
        for (var t : rows) {
            out.add(new LeaderRow(rank++, t.getValue(),
                    BigDecimal.valueOf(t.getScore()).setScale(2, RoundingMode.HALF_UP)));
        }
        return out;
    }

    /** A single scrip's position — O(log N), no scan. */
    public Long rankOf(String scrip) {
        Long r = redis.opsForZSet().reverseRank(key(), scrip);
        return r == null ? null : r + 1;
    }
}

public record LeaderRow(int rank, String scrip, BigDecimal turnover) {}
```

Hook it into order placement:
```java
turnoverService.record(cmd.scrip(), cmd.price().multiply(BigDecimal.valueOf(cmd.qty())));
```

**Verify:**
```bash
curl -s localhost:8080/api/dashboard/top-scrips | jq
# [ {"rank":1,"scrip":"GP","turnover":120000.00}, ... ]

rcli ZREVRANGE trade:turnover:2026-08-20 0 4 WITHSCORES
rcli ZREVRANK  trade:turnover:2026-08-20 GP     # 0 = first place
rcli ZCARD     trade:turnover:2026-08-20
rcli TTL       trade:turnover:2026-08-20        # ~604800
```

⚠️ **Scores are doubles** — exact only to 2^53. Fine for turnover *display*. Never make a sorted-set score the authoritative record of a monetary amount; store paisa as integers in PostgreSQL and treat this as a fast projection.

---

# Step 11 — Use case: reliable background jobs with Streams

**The real problem.** After an order is placed you must send a confirmation (email/SMS/push). You don't want that in the request path — it's slow and it fails. But you also must not silently lose notifications when a worker crashes mid-send.

A List queue (`LPUSH`/`BRPOP`) loses the job if the worker dies after popping. A **Stream** keeps it in the pending list until someone acknowledges it.

```java
@Service
@RequiredArgsConstructor
public class NotificationProducer {

    public static final String STREAM = "trade:notifications";
    private final StringRedisTemplate redis;

    public void enqueue(String orderId, String clientId, String channel) {
        var record = StreamRecords.newRecord()
                .in(STREAM)
                .ofMap(Map.of("orderId", orderId, "clientId", clientId, "channel", channel));
        redis.opsForStream().add(record,
                XAddOptions.maxlen(50_000).approximateTrimming(true));  // never unbounded
    }
}
```

```java
@Configuration
@RequiredArgsConstructor
@Slf4j
public class StreamConfig {

    public static final String GROUP = "notifier";

    @Bean
    public StreamMessageListenerContainer<String, MapRecord<String, String, String>> streamContainer(
            RedisConnectionFactory cf, NotificationListener listener) {

        // create the group once; ignore "BUSYGROUP" if it already exists
        try (var conn = cf.getConnection()) {
            conn.streamCommands().xGroupCreate(
                    NotificationProducer.STREAM.getBytes(), GROUP, ReadOffset.from("0"), true);
        } catch (RedisSystemException e) {
            log.debug("consumer group already exists");
        }

        var options = StreamMessageListenerContainer
                .StreamMessageListenerContainerOptions.builder()
                .pollTimeout(Duration.ofSeconds(2))
                .batchSize(50)
                .build();

        var container = StreamMessageListenerContainer.create(cf, options);

        // stable consumer name per pod — NOT a random UUID per restart
        String consumerName = System.getenv().getOrDefault("HOSTNAME", "local-" + System.getProperty("server.port", "8080"));

        container.receive(                                   // manual ack, NOT receiveAutoAck
                Consumer.from(GROUP, consumerName),
                StreamOffset.create(NotificationProducer.STREAM, ReadOffset.lastConsumed()),
                listener);

        container.start();
        return container;
    }
}

@Component
@RequiredArgsConstructor
@Slf4j
public class NotificationListener implements StreamListener<String, MapRecord<String, String, String>> {

    private final StringRedisTemplate redis;
    private final NotificationSender sender;

    @Override
    public void onMessage(MapRecord<String, String, String> record) {
        try {
            sender.send(record.getValue().get("clientId"),
                        record.getValue().get("orderId"),
                        record.getValue().get("channel"));

            redis.opsForStream().acknowledge(GROUP, record);   // ACK ONLY ON SUCCESS
        } catch (Exception e) {
            log.error("notification failed for {} — leaving unacked for retry",
                      record.getId(), e);
            // no ack → it stays in the PEL → XAUTOCLAIM will reassign it
        }
    }
}
```

The reaper — without this, a crashed pod's messages sit pending forever:

```java
@Component
@RequiredArgsConstructor
@Slf4j
public class StreamReaper {

    private static final int MAX_ATTEMPTS = 5;

    private final StringRedisTemplate redis;

    @Scheduled(fixedDelay = 60_000)
    public void reclaimStuck() {
        var ops = redis.opsForStream();
        PendingMessages pending = ops.pending(
                NotificationProducer.STREAM, GROUP, Range.unbounded(), 50L);

        String me = System.getenv().getOrDefault("HOSTNAME", "local-reaper");

        for (PendingMessage p : pending) {
            if (p.getElapsedTimeSinceLastDelivery().toSeconds() < 60) continue;

            if (p.getTotalDeliveryCount() >= MAX_ATTEMPTS) {
                // poison message: park it in a DLQ and stop retrying
                ops.add(StreamRecords.newRecord().in("trade:notifications:dlq")
                        .ofMap(Map.of("id", p.getId().getValue(),
                                      "attempts", String.valueOf(p.getTotalDeliveryCount()))));
                ops.acknowledge(NotificationProducer.STREAM, GROUP, p.getId());
                log.warn("dead-lettered {} after {} attempts", p.getId(), p.getTotalDeliveryCount());
                continue;
            }

            ops.claim(NotificationProducer.STREAM, GROUP, me,
                      XClaimOptions.minIdle(Duration.ofSeconds(60)).ids(p.getId()));
            log.info("reclaimed stuck message {}", p.getId());
        }
    }
}
```

**Verify:**
```bash
curl -s -X POST localhost:8080/api/orders -H 'Content-Type: application/json' \
  -H 'X-Client-Id: broker-7' -H 'Idempotency-Key: n-1' \
  -d '{"scrip":"BATBC","side":"BUY","qty":10,"price":510.00}' > /dev/null

rcli XLEN trade:notifications             # 1
rcli XINFO GROUPS trade:notifications     # consumers, pending count, last-delivered-id
rcli XPENDING trade:notifications notifier   # 0 pending once processed and acked

# simulate a failure: stop the app mid-processing, then
rcli XPENDING trade:notifications notifier - + 10
# shows: id, consumer, idle-ms, delivery-count   ← the safety net, visible

rcli XRANGE trade:notifications - + COUNT 5   # entries are STILL THERE after processing
```

**Why this beats a List queue:** entries stay after being read; the PEL records who has what; an unacked entry is recoverable. **Why not Kafka?** Since you already run Kafka, keep durable business events (trades, orders, audit) there — Streams are right for short-lived, in-service work queues where you don't want another topic and another consumer group to operate.

---

# Step 12 — Use case: survive a Redis outage

**The real problem.** Redis goes down for 30 seconds during a deploy. If your service returns 500s because a *cache* is unavailable, you've turned an optimisation into a single point of failure.

```
   ✗ Redis down → cache.get() throws → 500 → your service is DOWN
   ✓ Redis down → catch, log, query Postgres → slower, but SERVING
```

```java
@Configuration
@EnableCaching
@Slf4j
public class CacheResilienceConfig extends CachingConfigurerSupport {

    @Bean
    @Override
    public CacheErrorHandler errorHandler() {
        return new SimpleCacheErrorHandler() {
            @Override public void handleCacheGetError(RuntimeException e, Cache c, Object key) {
                log.warn("cache GET failed {}#{} — falling back to the database", c.getName(), key);
            }
            @Override public void handleCachePutError(RuntimeException e, Cache c, Object key, Object v) {
                log.warn("cache PUT failed {}#{}", c.getName(), key);
            }
            @Override public void handleCacheEvictError(RuntimeException e, Cache c, Object key) {
                log.warn("cache EVICT failed {}#{} — entry may be stale until TTL", c.getName(), key);
            }
        };
    }
}
```

Manual paths need the same treatment:
```java
private Optional<ScripDto> safeGet(String key) {
    try {
        return Optional.ofNullable((ScripDto) redis.opsForValue().get(key));
    } catch (RuntimeException e) {
        log.warn("redis unavailable, degrading to DB: {}", e.getMessage());
        return Optional.empty();          // a failure looks like a MISS
    }
}
```

**Decide deliberately which paths fail open vs closed:**

```
   FAIL OPEN (serve anyway)          FAIL CLOSED (reject)
   ────────────────────────          ────────────────────
   read cache            → DB        idempotency check → 503, don't risk a
   rate limiter          → allow?                        duplicate order
   leaderboard           → empty     distributed lock  → skip the job entirely
                                                         (better than running 3×)
```

Rate limiting is the interesting one: fail-open means an outage removes your protection; fail-closed means an outage blocks all traffic. For a trading UI: fail open on reads, fail closed on order submission.

**Verify — the most valuable five minutes in this guide:**
```bash
curl -s -o /dev/null -w "%{http_code} %{time_total}s\n" localhost:8080/api/scrips/v2/GP
# 200 0.004s   (cached)

docker pause lab-redis        # freeze, don't stop — this mimics a real failure
                              # (the port stays open, nothing answers)

curl -s -o /dev/null -w "%{http_code} %{time_total}s\n" localhost:8080/api/scrips/v2/GP
# 200 2.310s   ← 2s timeout + 0.3s DB. SLOW, but 200. This is the win.

docker unpause lab-redis
curl -s -o /dev/null -w "%{http_code} %{time_total}s\n" localhost:8080/api/scrips/v2/GP
# 200 0.004s   ← recovered automatically

curl -s localhost:8080/actuator/health | jq '.components.redis'
```

If you got a 500 there, fix it before you ship. `docker pause` is the honest test: `docker stop` closes the socket and clients fail instantly, but real outages usually look like a process that's alive and not responding.

---

# Step 13 — Prove it with Testcontainers

```java
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class CachingIntegrationTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379)
            .withCommand("redis-server", "--save", "", "--appendonly", "no")
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n", 1));

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.data.redis.host", redis::getHost);
        r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        r.add("spring.data.redis.password", () -> "");
        r.add("spring.datasource.url", postgres::getJdbcUrl);
        r.add("spring.datasource.username", postgres::getUsername);
        r.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired ScripService scripService;
    @Autowired CacheManager cacheManager;
    @Autowired StringRedisTemplate redisTemplate;
    @MockBean ScripRepository repo;   // so we can count DB calls

    @AfterEach
    void clear() {
        cacheManager.getCacheNames().forEach(n -> cacheManager.getCache(n).clear());
    }

    @Test
    void second_call_is_served_from_cache() {
        when(repo.findByCodeSlow("GP")).thenReturn(Optional.of(sampleScrip()));

        scripService.get("GP");
        scripService.get("GP");

        verify(repo, times(1)).findByCodeSlow("GP");   // the DB was hit ONCE
    }

    @Test
    void ttl_is_actually_applied() {
        when(repo.findByCodeSlow("GP")).thenReturn(Optional.of(sampleScrip()));
        scripService.get("GP");

        Long ttl = redisTemplate.getExpire("trade:cache:v1:scrip:GP");
        assertThat(ttl).isBetween(1L, 1800L);          // not -1 (no expiry!)
    }

    @Test
    void eviction_removes_the_entry() {
        when(repo.findByCodeSlow("GP")).thenReturn(Optional.of(sampleScrip()));
        scripService.get("GP");

        cacheManager.getCache("scrip").evict("GP");

        assertThat(redisTemplate.hasKey("trade:cache:v1:scrip:GP")).isFalse();
    }

    @Test
    void rate_limiter_blocks_after_capacity() {
        for (int i = 0; i < 20; i++) assertThat(limiter.check("c1", 20, 5).allowed()).isTrue();
        assertThat(limiter.check("c1", 20, 5).allowed()).isFalse();
    }
}
```

**The four tests worth writing for any Redis code:** the DB is hit once for two calls; a TTL is actually set (`getExpire` ≠ -1 — the single most common silent bug); eviction really removes the key; and the service still works when Redis is stopped.

**On Podman**, add:
```bash
systemctl --user enable --now podman.socket
export DOCKER_HOST="unix://$XDG_RUNTIME_DIR/podman/podman.sock"
export TESTCONTAINERS_RYUK_DISABLED=true
```

---

# The final keyspace

After working through every step, this is what's in Redis — one glance shows the whole design:

```bash
rcli --scan --pattern 'trade:*' | sort
```
```
   trade:cache:v1:scrip:GP          cached DTO           TTL 30m   Step 4
   trade:rl:broker-7                token bucket (hash)  TTL ~8s   Step 6
   trade:idem:broker-7:abc-123      idempotency record   TTL 24h   Step 7
   trade:lock:eod-settlement        distributed lock     TTL 15m   Step 8
   trade:turnover:2026-08-20        leaderboard (zset)   TTL 7d    Step 10
   trade:notifications              work queue (stream)  MAXLEN    Step 11
```

**Every key has a TTL or a bound.** That is the single habit that separates a Redis you can run from a Redis that pages you at 3 a.m.

## Pre-production checklist

```
   [ ] every key has a TTL, a MAXLEN, or a written reason it doesn't
   [ ] maxmemory set, and maxmemory-policy chosen deliberately
   [ ] container memory limit ≈ 2× maxmemory
   [ ] a Redis outage degrades the service, never breaks it (Step 12 proven)
   [ ] cache hit ratio on a dashboard; alert if it drops
   [ ] no KEYS, no FLUSHALL, no unbounded HGETALL/SMEMBERS in the codebase
   [ ] requirepass or ACL; not exposed on a public interface
   [ ] key names versioned (v1:) so a DTO change can't break deserialization
   [ ] serializers explicit — no JDK serialization anywhere
   [ ] every cached type round-trips LocalDateTime/BigDecimal (tested)
   [ ] Testcontainers integration tests, not embedded-redis
```

## Where each step's deeper theory lives

```
   Step 3–5   cache patterns, the 4 diseases   → redis-from-zero ch.7, redis-lab §4–5
   Step 6     Lua, rate limiter variants       → redis-from-zero ch.9, redis-lab §7
   Step 7–8   locks, fencing, Redlock critique → redis-from-zero ch.8, redis-lab §6
   Step 9     Pub/Sub semantics                → redis-from-zero §5.7
   Step 10    sorted sets in depth             → redis-from-zero §5.5
   Step 11    Streams, PEL, XAUTOCLAIM         → redis-from-zero §5.6, redis-lab §8.5
   Step 12    memory, eviction, ops            → redis-from-zero ch.11–12, redis-lab §9
   containers, Sentinel, Cluster               → redis-docker-lab
```

---

# Appendix — `application.properties` for every Redis topology

The other notes in this set show YAML in places. Here is the same configuration in properties form, so you never have to translate.

## Standalone (what this guide uses)
```properties
spring.data.redis.host=${REDIS_HOST:localhost}
spring.data.redis.port=${REDIS_PORT:6379}
spring.data.redis.password=${REDIS_PASSWORD:}
spring.data.redis.database=0
spring.data.redis.timeout=2s
spring.data.redis.connect-timeout=1s
spring.data.redis.client-name=trade-service
```

## Lettuce pool and shutdown
```properties
spring.data.redis.client-type=lettuce
spring.data.redis.lettuce.pool.enabled=true
spring.data.redis.lettuce.pool.max-active=16
spring.data.redis.lettuce.pool.max-idle=8
spring.data.redis.lettuce.pool.min-idle=2
spring.data.redis.lettuce.pool.max-wait=500ms
spring.data.redis.lettuce.shutdown-timeout=200ms
```
A Lettuce connection is thread-safe and multiplexed, so the pool matters only for commands that pin a connection - blocking pops, `MULTI/EXEC`, and Pub/Sub subscriptions.

## Jedis instead of Lettuce
```properties
spring.data.redis.client-type=jedis
spring.data.redis.jedis.pool.max-active=32
spring.data.redis.jedis.pool.max-idle=16
spring.data.redis.jedis.pool.min-idle=4
spring.data.redis.jedis.pool.max-wait=500ms
```
Jedis connections are not thread-safe, so every concurrent call needs its own pooled connection - size the pool at or above your Tomcat thread count or you will see `Could not get a resource from the pool` under load.

## Sentinel (automatic failover)
```properties
spring.data.redis.sentinel.master=mymaster
spring.data.redis.sentinel.nodes=localhost:26379,localhost:26380,localhost:26381
spring.data.redis.sentinel.password=${SENTINEL_PASSWORD:}
spring.data.redis.password=${REDIS_PASSWORD:devpass}
```
`sentinel.password` authenticates to the Sentinels themselves; `spring.data.redis.password` authenticates to the data node. They are different credentials and mixing them up produces a confusing `NOAUTH` at startup.

## Cluster (sharding)
```properties
spring.data.redis.cluster.nodes=127.0.0.1:7001,127.0.0.1:7002,127.0.0.1:7003
spring.data.redis.cluster.max-redirects=3
spring.data.redis.password=${REDIS_PASSWORD:}
```
List only a few seed nodes - the client discovers the rest. `database` is ignored in Cluster mode; only DB 0 exists.

## TLS
```properties
spring.data.redis.ssl.enabled=true
spring.data.redis.ssl.bundle=redis-bundle

spring.ssl.bundle.jks.redis-bundle.truststore.location=classpath:redis-truststore.p12
spring.ssl.bundle.jks.redis-bundle.truststore.password=${TRUSTSTORE_PASSWORD}
```

## Connection URL form (one line instead of four)
```properties
spring.data.redis.url=redis://:devpass@localhost:6379/0
# TLS:
spring.data.redis.url=rediss://:devpass@redis.internal:6380/0
```
The note the leading colon: the username is empty. `spring.data.redis.url` overrides `host`, `port`, `password` and `database` if you set both - a classic "my password change had no effect" bug.

## Spring Session (shared login across pods)
```properties
spring.session.store-type=redis
spring.session.timeout=30m
spring.session.redis.namespace=trade:session
spring.session.redis.flush-mode=on_save
spring.session.redis.repository-type=indexed
```
`repository-type=indexed` is required for `findByPrincipalName` and concurrent-session control, and needs `notify-keyspace-events Egx` on the server for expiry cleanup. Use `default` if you don't need those - it's cheaper.

## Cache defaults without writing a `RedisCacheManager` bean
```properties
spring.cache.type=redis
spring.cache.redis.time-to-live=10m
spring.cache.redis.key-prefix=trade:cache:v1:
spring.cache.redis.use-key-prefix=true
spring.cache.redis.cache-null-values=true
spring.cache.redis.enable-statistics=true
```
This is enough for a simple service. You still need the Java `@Bean` from Step 4 for per-cache TTLs (30 minutes for scrips, 30 seconds for order views) and for JSON serialization - properties can't express either.

## Spring Cloud Gateway rate limiter
YAML nests these under a list; in properties you index the list explicitly:
```properties
spring.cloud.gateway.routes[0].id=orders
spring.cloud.gateway.routes[0].uri=lb://order-service
spring.cloud.gateway.routes[0].predicates[0]=Path=/api/orders/**
spring.cloud.gateway.routes[0].filters[0].name=RequestRateLimiter
spring.cloud.gateway.routes[0].filters[0].args.redis-rate-limiter.replenishRate=20
spring.cloud.gateway.routes[0].filters[0].args.redis-rate-limiter.burstCapacity=40
spring.cloud.gateway.routes[0].filters[0].args.redis-rate-limiter.requestedTokens=1
spring.cloud.gateway.routes[0].filters[0].args.key-resolver=#{@principalKeyResolver}
```
This is the one place YAML is genuinely more readable. With more than two or three routes, keep the gateway on YAML and everything else on properties - Spring reads both at once, with `.properties` winning on conflicts.

## Testcontainers (properties are set in Java, not in a file)
```java
@DynamicPropertySource
static void props(DynamicPropertyRegistry r) {
    r.add("spring.data.redis.host", redis::getHost);
    r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    r.add("spring.data.redis.password", () -> "");
}
```

## Quick YAML to properties translation rules
```
   YAML                              PROPERTIES
   ────                              ──────────
   spring:                           spring.data.redis.host=localhost
     data:
       redis:
         host: localhost

   nodes:                            spring.data.redis.cluster.nodes=h1:6379,h2:6379
     - h1:6379
     - h2:6379

   routes:                           spring.cloud.gateway.routes[0].id=orders
     - id: orders                    spring.cloud.gateway.routes[0].uri=lb://svc
       uri: lb://svc

   timeout: 2s                       spring.data.redis.timeout=2s
   password: ${REDIS_PASSWORD:x}     spring.data.redis.password=${REDIS_PASSWORD:x}
```
