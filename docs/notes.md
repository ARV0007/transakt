# Transakt — Learning Notes

Concept explanations behind every decision in this project.

---

## Day 1 — Tooling and Git

### Why Java 21 and not Java 26?
Java releases a new version every six months, but only every few are **LTS (Long Term Support)** — 8, 11, 17, 21, 25. Non-LTS releases stop receiving updates after six months, so production systems never run them. Spring, libraries, and cloud platforms all target LTS first.
**Without this choice:** brand-new JDKs frequently break compiler-hooking tools like Lombok, and my practice environment wouldn't match any real codebase.

### Commit vs push
A **commit** saves a snapshot into the local `.git` folder on my machine. A **push** uploads commits that GitHub doesn't have yet. They are separate on purpose: you can commit offline and reorganise history before sharing it.

### .gitignore only blocks untracked files
`.gitignore` means "never start tracking these". It does **not** untrack files Git already knows about. I committed `.idea/` before writing the rule, so the rule did nothing. `git rm -r --cached .idea` removes files from Git's index while leaving them on disk.

### OAuth (seen in the wild)
Authorising IntelliJ to push to GitHub used OAuth: instead of giving JetBrains my GitHub password, GitHub asked *me* to approve a specific set of permissions and issued JetBrains a scoped token. Same pattern I'll implement with Google login in the security phase.

---

## Day 2 — Spring Boot foundations

### Maven and pom.xml
Maven is the build tool. `pom.xml` (Project Object Model) declares project identity (groupId, artifactId, version), dependencies, and build plugins. Maven downloads dependencies from Maven Central into a local `~/.m2` cache and places them on the classpath when compiling and running.

### The parent POM manages versions
My dependencies have no `<version>` tags. `spring-boot-starter-parent` supplies them — it's a curated list pinning hundreds of libraries to versions tested together. Changing one parent version moves the whole stack coherently.
**Without it:** dependency hell — manually matching Spring, Jackson, Tomcat, and Hibernate versions that actually work together.

### Starters
`spring-boot-starter-web` is not one library but a bundle: Spring MVC + embedded Tomcat + Jackson + validation. One dependency line, a complete web stack.

### Auto-configuration — the core Spring Boot idea
`@SpringBootApplication` combines three annotations:
- `@ComponentScan` — scans this class's package and all sub-packages for annotated classes and registers them. **This is why all my code must live under `com.transakt.transakt`.**
- `@EnableAutoConfiguration` — inspects the classpath at startup and applies defaults: "Tomcat is present, so start a web server on 8080; Jackson is present, so configure JSON conversion."
- `@Configuration` — allows this class to define beans itself.

Auto-configuration is conditional: it backs off whenever I define my own bean for the same job. Convention with an override, not magic.

### Embedded Tomcat
Traditional Java deployment meant installing a Tomcat server and deploying a WAR file into it. Spring Boot inverts this: Tomcat is a library *inside* my app, packaged into one executable JAR. `java -jar transakt.jar` runs everything. This is exactly what makes Docker packaging simple later.

### The request lifecycle
1. The client opens a TCP connection to port 8080 and sends raw HTTP text.
2. Tomcat parses those bytes into an `HttpServletRequest` object.
3. The **DispatcherServlet** — Spring MVC's single front door for every request — consults a handler-mapping table built at startup by scanning `@GetMapping` / `@PostMapping` annotations.
4. It invokes my controller method, converting URL segments and the JSON body into Java parameters.
5. My return value is passed to Jackson (because of `@RestController`) and serialised to JSON.
6. Tomcat writes the HTTP response with status 200 and `Content-Type: application/json`.

I wrote none of steps 1, 2, 3, 5, or 6 — that's the framework earning its place.

---

## Day 3 — Layers, beans, and the first domain object

### Layered architecture
- **Controller** — HTTP concerns only: read the request, call a service, return a result.
- **Service** — business logic: generate IDs, enforce rules, coordinate work.
- **Store / Repository** — data access.

**Why:** each layer changes independently. Swapping the HashMap for PostgreSQL will touch only the bottom layer. Business rules can be tested without HTTP. A second entry point (CLI, scheduled job) would reuse the same service.

### Inversion of Control and Dependency Injection
I never write `new MerchantService()`. At startup Spring:
1. scans and finds `@Service MerchantService`,
2. creates **one** instance and stores it in the application context (the IoC container),
3. finds `MerchantController`, whose constructor requires a `MerchantService`,
4. passes the existing instance in.

"Inversion of control" = the framework controls object creation and lifetime, not me. I declare what I need; Spring supplies it.

**Constructor injection** (what I used) beats field injection with `@Autowired`: the field can be `final`, dependencies are visible in the signature, and the object can never exist half-built. It also makes unit testing trivial — pass in a fake service.

### What a "bean" actually is
A bean is simply an object Spring created and manages. `@Service`, `@RestController`, `@Repository`, and `@Component` all register one — they are specialisations of `@Component` whose different names document intent and let tooling target specific layers.

### Lombok
An annotation processor that generates code at compile time. `@Data` produces getters, setters, `toString`, `equals`, and `hashCode` — roughly 120 lines I didn't write. `@NoArgsConstructor` is required by Jackson, which creates an empty object and then calls setters. IntelliJ needs "Enable annotation processing" switched on, otherwise it compiles without the generated methods and reports errors that aren't real.

### Web annotations used
- `@RequestMapping("/api/v1/merchants")` on the class — a shared URL prefix for every method inside.
- `@RequestBody` — Jackson deserialises the JSON body into a `Merchant`, matching JSON keys to field names.
- `@PathVariable` — extracts a URL segment (`{id}`) into a method parameter.

### Server-controlled fields
`id` and `createdAt` are set inside the service, never taken from the client. In a payment system this is a security boundary, not a style preference: a client that can choose its own identifier can overwrite another merchant's record.

### Why the in-memory HashMap must be replaced
Verified by experiment: created a merchant, restarted the app, fetched it — gone.
- Data lives in the JVM heap, so a restart or crash destroys everything.
- Two app instances behind a load balancer would each hold different data.
- No querying — "find by email" would mean scanning every entry.
- `HashMap` is not thread-safe; concurrent requests can corrupt it.
- Memory is finite; a real merchant table doesn't fit in RAM.

A database solves durability, shared state, querying, and concurrency. That is the entire reason JPA and PostgreSQL arrive next.

---

## Day 4 — Real database with PostgreSQL and JPA

### The problem we solved
The HashMap lost all data on restart. A payment system cannot forget its merchants. We moved storage to PostgreSQL, a database that writes to disk and survives restarts, crashes, and multiple app instances.

### JPA, Hibernate, Spring Data JPA — three names, what each is
- **JPA** is a specification — a standard set of rules for mapping Java objects to database rows. It's an interface, not code.
- **Hibernate** is the implementation of JPA that actually does the work — generating SQL, managing the session.
- **Spring Data JPA** sits on top and removes the boilerplate: you declare repository interfaces and it writes the implementations.

### Entity mapping
`@Entity` marks a class as a database table. `@Id` marks the primary key. `@Column` maps a field to a column and can enforce constraints (`nullable = false`, `unique = true`). Java uses camelCase, SQL uses snake_case, so `@Column(name = "business_name")` bridges the two. `updatable = false` on createdAt makes "never change this after insert" a structural rule, not a hope.

### ddl-auto: update
Hibernate reads the entity classes at startup and creates or alters the tables to match. This is why no CREATE TABLE was ever written by hand. In production this is set to `validate` (verify the schema matches, change nothing) or `none`, with schema changes managed by migration tools like Flyway. `update` is a learning convenience.

### The repository — the magic trick
`MerchantRepository extends JpaRepository<Merchant, String>` is an empty interface. From the two type parameters (the entity and its id type), Spring Data generates save, findById, findAll, deleteById, existsById, count and more, each backed by real SQL. Spring creates a proxy implementing the interface at startup and registers it as a bean. No @Repository annotation is needed — extending JpaRepository is enough.

### Optional
findById returns Optional<Merchant>, not Merchant. This forces the caller to acknowledge the row might not exist. `.orElse(null)` unwraps it, returning null when absent. It is Java's structural answer to null-pointer bugs.

### open-in-view: false
By default Spring keeps the database session open until the HTTP response is fully written, which can trigger surprise queries during JSON serialization and hides N+1 problems. Disabling it keeps database access inside the service layer where it belongs. This is a known Spring interview topic.

### show-sql: true
Prints every SQL statement Hibernate generates to the console. The best learning setting available — you watch exactly what your Java produces, including the insert and select statements behind save() and findById().

---

## Day 5 — Payments and the double-entry ledger

### The problem
Storing "merchant balance = 500" is unsafe: a bug, a crash mid-update, or two concurrent requests can corrupt it, and there is nothing to check the number against. In a payment system, a silently wrong balance is catastrophic and unauditable.

### Double-entry bookkeeping
The 500-year-old accounting rule that every serious financial system still uses: every movement of money is recorded twice — once as money leaving (a debit), once as money arriving (a credit) — and the two entries are equal. A balance is never stored or edited; it is the sum of all entries for an account. Because the two sides must always net to zero, any corruption makes the books stop balancing, so errors are detectable before money is lost. Entries are append-only: never changed, never deleted, giving a permanent tamper-evident trail.

In Transakt, creating a ₹500 payment writes a CREDIT of 50000 to the merchant's account and a DEBIT of 50000 from the gateway account. Equal and opposite.

### Money as integers, not decimals
Amounts are stored as paise in a Long (₹500 = 50000), never as a decimal rupee value. Floating-point cannot represent values like 0.1 exactly, so decimal arithmetic accumulates rounding errors — unacceptable for money. Integers of the smallest unit are exact; format to rupees only for display.

### Enums for fixed sets of values
PaymentStatus (PENDING, CAPTURED, FAILED) and EntryDirection (DEBIT, CREDIT) are Java enums, not Strings. The compiler then rejects an invalid value like "SUCESS"; a String would store any garbage. @Enumerated(EnumType.STRING) stores the readable word in the database rather than a fragile ordinal number.

### Transactions and @Transactional
Creating a payment is three database writes (the payment plus two ledger entries). If the app crashed after the payment but before the ledger entries, money would have "moved" with no accounting record. A transaction makes the three writes one indivisible unit: either all succeed and commit together, or any failure rolls all of them back. This is the Atomicity in ACID. Spring provides it with a single @Transactional annotation on the method — it opens a transaction on entry and commits on normal return, rolling back on a runtime exception.

### Derived query methods
LedgerEntryRepository declares `List<LedgerEntry> findByPaymentId(String paymentId)` and nothing else. Spring Data reads the method name, understands "find rows where paymentId equals the argument," and generates the SQL. The method name is the query.

### Nested resource URLs
GET /api/v1/payments/{id}/ledger exposes the ledger belonging to a payment — a related sub-resource under its parent. This is standard REST design for expressing "the X that belongs to this Y."

---

## Day 6 — Validation and global error handling

### The problem
Without validation, the API accepted nonsense (a payment of -500). Without a central error handler, a bad request returned a 5.6 KB stack trace exposing internal class names, with the useful message buried at the bottom.

### DTOs (Data Transfer Objects)
Controllers no longer accept the Payment entity directly. A CreatePaymentRequest holds only the fields a client may send (merchantId, amountPaise, currency) — not id, status, or createdAt. The controller maps the DTO into a Payment entity. Benefits: the client structurally cannot set internal fields; the public API contract is decoupled from the database schema, so one can change without breaking the other; and validation rules live on the DTO.

### Bean Validation
Rules are declared as annotations on the DTO fields: @NotBlank (present and non-empty), @NotNull (present), @Positive (greater than zero). @Valid on the controller parameter activates them — without @Valid the annotations do nothing. Rules are declared once on the data, not scattered as if-checks through the code.

### @RestControllerAdvice — centralized error handling
One class annotated @RestControllerAdvice handles exceptions from every controller. @ExceptionHandler(SomeException.class) maps an exception type to a method that returns a clean response. MethodArgumentNotValidException (thrown by @Valid on failure) is caught and turned into a small {field: message} map with a 400. This replaces scattered try-catch blocks with a single source of truth for error responses.

### ResponseEntity
Lets a handler control both the response body and the HTTP status code precisely — 400 for validation, 404 for not-found.

### Fail loudly, not silently
getById changed from .orElse(null) to .orElseThrow(new ResourceNotFoundException(...)). Returning null forces every caller to remember a null check and causes a mysterious NullPointerException later if they forget. Throwing fails immediately at the real cause with a clear message, which the global handler turns into a proper 404. A missing record is now an explicit 404, not a misleading empty 200.

### Custom exceptions
ResourceNotFoundException extends RuntimeException so it can be thrown anywhere without cluttering method signatures. Its message travels to the global handler.

---

## Day 7 — API key authentication with Spring Security

### The problem
Every endpoint was open. Anyone who could reach the server could create payments or read any merchant's ledger. For a payment system that is unacceptable — the entire product is trust.

### Two kinds of caller, two kinds of credential
A payment gateway is called by machines and by people, and they authenticate differently. A merchant's backend server proves itself with an API key sent on every request — like a staff badge. A human logging into a dashboard uses email and password and receives a session token (JWT). Today covers the first, which is what protects the payment API itself.

### Spring Security is secure by default
Adding the dependency immediately locked every endpoint and generated a random password at startup. Nothing was configured yet — the framework's stance is "deny everything until told otherwise." The job then is to open specific doors, not to add locks.

### Filters — the guard before the waiter
A filter runs on every request before it reaches any controller. Spring Security is built as a chain of these. ApiKeyFilter extends OncePerRequestFilter, reads the X-API-Key header, looks the key up via findByApiKey, and if it matches a merchant, marks the request authenticated in the SecurityContext, recording which merchant it is. If no key or an unknown key, it does nothing and the request stays unauthenticated. addFilterBefore inserts it into the chain.

### SecurityFilterChain configuration
requestMatchers declares per-path rules: /api/v1/health and /api/v1/merchants are permitAll, anyRequest().authenticated() covers the rest — critically /api/v1/payments. CSRF is disabled because CSRF protection targets browser form posts, not stateless APIs.

### The bootstrap problem
Merchant creation is left open deliberately: a new merchant needs to exist before it can have a key, so requiring a key to get your first key is circular. Real systems solve this with a separate admin or signup path.

### 401 vs 403
401 Unauthorized means "I don't know who you are." 403 Forbidden means "I know a request arrived but you are not permitted." Sending an unrecognised key produced 403 — the filter ran, found no matching merchant, and Security refused the request.

### Key format conventions
Keys are prefixed: tk_ for Transakt, as Stripe uses sk_ and Razorpay rzp_. A prefix makes a key instantly recognisable and easy to scan for if one leaks into logs or a repository.

### Dependency versions can break at runtime, not just compile time
Spring Boot 4.1.0 had no matching spring-boot-starter-security. Pinning the starter to 3.4.1 let the project compile, but at runtime the security library and the core disagreed on where HttpSecurity lived, so the bean could not be found. The correct fix was aligning the whole project to one generation (Boot 3.4.1) and letting the parent POM manage every version — which also required renaming spring-boot-starter-webmvc to spring-boot-starter-web and webmvc-test to test, since artifact names changed between major versions.

---

## Day 8 — Passwords, JSON Web Tokens, and roles

### The problem
Day 7 closed the payment API to machines, but there is still no way for a *person* to log in. A merchant who wants to open a dashboard and look at their own payments has no credential to offer — a Merchant row has a name, an email, and an API key, and nothing a human could type into a login form.

Handing that human the API key instead would be the wrong move twice over. It never expires, so a leak is permanent. And it carries no notion of role, so there is no way to distinguish a merchant from an admin.

### Why passwords are never stored
If `hunter2` sits in a column and the database leaks, every merchant's password is public. Worse, people reuse passwords, so the leak reaches their email accounts and their banks too.

Instead the database stores a **fingerprint**. On login the incoming plaintext is fingerprinted and the two fingerprints are compared. The original string exists nowhere — not in a column, not in a log, not in a backup.

### Why BCrypt and not SHA-256
**BCrypt is deliberately slow**, and that is the entire feature. A fast hash lets an attacker holding a stolen database try billions of candidates per second. BCrypt takes roughly 100ms per attempt. On a login endpoint that is invisible; against millions of guesses it is ruinous.

**BCrypt salts automatically.** Random noise is mixed into the password before hashing, so two merchants who both chose `hunter2` end up with completely different hashes. Without salting, an attacker precomputes a table of common passwords once and cracks every account in the database simultaneously.

The salt is stored *inside* the hash string, which is why there is no separate salt column and why the salt is never managed by hand.

### Anatomy of the stored value
```
$2a$10$Wrs1LY3CQTEeu2uMI7QMU.ufs2d2/MChD46dl4m0doW7scVCLqP2i
 └┬┘ └┬┘ └───────────────────────┬──────────────────────────┘
  │   │                          └── salt + hash
  │   └── cost factor: 2^10 rounds
  └── algorithm version
```
Always exactly 60 characters. A common production bug is setting the column to VARCHAR(20) while thinking about password *length*, which silently truncates every hash.

### @JsonProperty(WRITE_ONLY)
`POST /api/v1/merchants` is a public signup endpoint. Without this annotation Jackson would serialise the password field into every response, and every hash in the system would be one public URL away.

WRITE_ONLY means Jackson accepts the field coming *in* from a request body and never writes it *out*. Same instinct as the Day 6 DTOs: make the unsafe thing structurally impossible rather than relying on remembering.

### @Configuration versus @Service — two ways Spring learns about beans
`@Service`, `@Component`, `@RestController` all say **"this class *is* a bean"** — Spring scans, finds the annotation, and builds one instance. The class itself is the product.

`@Configuration` says **"this class is a *source of* beans"** — Spring ignores the object and instead calls the `@Bean` methods inside it, keeping whatever they return. The class is a factory.

Why does PasswordEncoder need the factory treatment? Because BCryptPasswordEncoder lives inside Spring Security's jar. I do not own that source file, so I cannot annotate it. A `@Bean` method is the only route into the container.

This pattern will recur for every third-party object from now on — RestTemplate, ObjectMapper, Redis clients, Kafka producers. Anything I did not write arrives through a `@Bean` method.

### Why the encoder lives in its own class
SecurityConfig takes ApiKeyFilter through its constructor. If ApiKeyFilter reached for MerchantService, and MerchantService needed PasswordEncoder, and PasswordEncoder lived inside SecurityConfig, that is a ring with no starting point — Spring refuses to boot with "the dependencies of some of the beans form a cycle."

Putting the bean in its own PasswordConfig breaks the ring, because nothing in that chain depends on PasswordConfig. It is also simply tidier: SecurityConfig's job is describing the filter chain, and password hashing is a separate concern that happens to be security-adjacent.

### Return the interface, not the implementation
The bean method returns `PasswordEncoder`, not `BCryptPasswordEncoder`. Every class that injects it only knows "something that can encode and match passwords." Migrating to Argon2 later changes one line and nothing else notices — the same move that paid off on Day 4, when the controller talked to a repository interface and the HashMap-to-PostgreSQL swap left it untouched.

### What a JWT actually is
Three Base64 chunks joined by dots:
```
eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0QHNob3AuY29tIn0.7Kx2mQ...
      header                 payload                  signature
```
The **header** names the algorithm. The **payload** holds the claims — who you are, when the token was issued, when it dies. The **signature** is an HMAC over the first two parts, computed with a secret only the server holds.

### The payload is encoded, not encrypted
This is the part almost everyone gets wrong. Anyone holding the token can decode the payload and read every claim — paste one into jwt.io and the data appears in plain text.

The signature hides nothing. It proves nothing was **altered**: change one character of the payload and the recomputed signature stops matching, so the server rejects it.

The rule that follows is absolute — never put a secret in a token. No passwords, no card numbers. `merchantId` is fine because an identifier is not a credential.

### Standard claims versus custom claims
`sub` (subject), `iat` (issued at) and `exp` (expiration) are RFC-standard, which is why jjwt gives them dedicated builder methods and checks `exp` automatically when parsing.

`merchantId` and `role` are custom — arbitrary key/value pairs added by hand. They are the whole payoff over API keys: when a request arrives, the filter reads the merchant's identity and permission level straight out of the token, with no database lookup. That is what "stateless" means in practice, and why authentication cost stays flat as the merchant table grows.

### Why the signing key is built once
`Keys.hmacShaKeyFor(...)` sits in the constructor, not inside generateToken. Deriving a SecretKey from a string is real computation, and doing it per login would be waste. Build once at startup, reuse forever — the same instinct as the PasswordEncoder bean.

The field is `final` for a reason beyond style: if the signing key could change at runtime, every token already issued would silently stop verifying.

### Why the secret must be at least 32 characters
HS256 needs a 256-bit key, and 256 ÷ 8 = 32 bytes. jjwt checks this at startup and throws WeakKeyException rather than quietly shipping weak crypto.

The value is read as `${JWT_SECRET:}` — the environment variable, or nothing. With nothing, the app makes a random key for that run and logs a warning: safe, but a restart signs everyone out, so production sets a real one. There used to be a default written here. The repository is public, so anybody could have signed tokens with it on a deploy that forgot the variable; the app now refuses to start with that old value.

### Verification cannot be skipped
```java
Jwts.parser()
    .verifyWith(key)      // not optional
    .build()
    .parseSignedClaims(token)
    .getPayload();
```
There is no path in this API that hands back claims without checking the signature first. A tampered or expired token throws before anything downstream sees the data. The library removes the unsafe path rather than documenting it as a bad idea.

### Maven runtime scope as an API guardrail
jjwt ships as three artifacts. `jjwt-api` holds the interfaces and is compile scope, because my code imports from it. `jjwt-impl` and `jjwt-jackson` are **runtime** scope: on the classpath when the application runs, but invisible to the compiler. I therefore physically cannot import an internal class by accident. The build file is enforcing "code against the interface."

These three carry explicit `<version>` tags, unlike every Spring dependency, because the parent POM only manages versions inside its own ecosystem and jjwt is not part of it.

### jjwt 0.12 was a breaking release
`setSubject`, `setExpiration`, `setSigningKey` and `parseClaimsJws` became `subject`, `expiration`, `verifyWith` and `parseSignedClaims`. Version 0.13.0 is API-identical to 0.12.x. Practical consequence: almost every JWT tutorial online predates the change and will not compile.

### Don't overload a method that makes different guarantees
While adding the role claim I briefly had two `generateToken` methods — a two-argument one and a three-argument one. Java allows it, and it compiles, but the two produce *different kinds of token*: one carries a role, one does not. At a call site they look interchangeable.

Calling the old one by accident would have minted a token that authenticates perfectly and has no role, so every admin endpoint would return 403 with no visible cause. Deleting the old method turned that silent runtime bug into a compile error naming the exact line. Overloading is for "same job, different inputs" — not "same name, different guarantees."

### The login endpoint
Login does three things: find the merchant by email in one indexed query, check the password, mint a token.

The password check runs in a direction worth being precise about. `passwordEncoder.matches(raw, storedHash)` does not decrypt anything — BCrypt is one-way and cannot be reversed. It pulls the salt out of the stored hash, hashes the incoming plaintext with that same salt and cost factor, and compares the two results. Argument order matters: raw first, stored hash second. Swap them and it silently returns false forever.

The endpoint must be `permitAll`. `anyRequest().authenticated()` would otherwise block it, and you would need a token to obtain a token — the same circular bootstrap that already applies to merchant signup.

### Why both failure paths return the same message
Wrong password and unknown email both throw `InvalidCredentialsException("Invalid email or password")`. Never "no such user" versus "wrong password".

Distinct messages let an attacker feed in a list of addresses and learn which ones are registered, purely from which error comes back. That is **email enumeration**, and it is a routine finding in security audits — the information leak is not the password, it is the fact that an account exists at all.

There is a subtler version of the same leak that the generic message does not close. When the email does not exist, the method returns immediately. When it does, a ~100ms BCrypt comparison runs first. An attacker timing the responses can still tell the difference. Real systems run a dummy BCrypt comparison against a throwaway hash in the not-found branch so both paths take roughly the same time. Not implemented here, but worth knowing — it is the answer that shows you thought past the obvious one.

### 401 versus 403, revisited
A failed login returns **401**. Identity was never established, so the honest answer is "I don't know who you are." A caller who authenticated correctly but lacks the role gets **403** — "I know exactly who you are, and no."

### The Bearer scheme
The `Authorization` header supports several schemes: `Basic`, `Digest`, `Bearer`. The prefix tells the server how to interpret what follows, which is why the filter checks `startsWith("Bearer ")` and then takes `substring(7)` — seven characters for `Bearer` plus the space.

`Bearer` means literally that: whoever bears this token is treated as its owner, no further proof required. That is why a leaked token is as good as a password until it expires, and why the expiry is short.

### Why the auth filter never rejects
`JwtAuthFilter` has no 401s, no 403s, no early returns. Its only job is: *if a valid token is present, record who it belongs to.* No token or a bad one, and it does nothing — the request continues, still unauthenticated.

Deciding whether an unauthenticated request is allowed belongs to `SecurityConfig`. That separation is why two filters can share one chain without either knowing the other's rules.

The try/catch is not defensive padding either. An expired token throws `ExpiredJwtException`; a tampered one throws `SignatureException`. Let either escape and Spring returns a 500 with a stack trace — which is both ugly and a small information leak, since the error text tells an attacker whether their forgery failed on the signature or on the expiry.

### Filter order, stated rather than inherited
Both filters go into the chain with `addFilterBefore`. The second call anchors to `ApiKeyFilter.class` rather than to `UsernamePasswordAuthenticationFilter.class` again, which fixes the relative order in writing instead of leaving it to insertion mechanics.

Both filters also guard on `SecurityContextHolder.getContext().getAuthentication() == null`, so whichever runs second cannot overwrite the first one's work. No request carries both credentials today, which is precisely why that bug would have surfaced in six months rather than now.

### Roles, and the prefix that is not optional
Spring Security has a convention that is easy to miss and expensive to get wrong:

> `hasRole("ADMIN")` looks for an authority literally named `ROLE_ADMIN`.

It prepends the prefix when checking, so you must write it when creating: `new SimpleGrantedAuthority("ROLE_" + role)`. Store plain `"ADMIN"` and every check fails silently — no exception, no warning, just a 403 with nothing to explain it.

The null guard matters too. Any token minted before the role claim existed returns `null` from `extractRole`, and `"ROLE_" + null` produces the authority `"ROLE_null"` — an authentication that looks entirely valid and matches nothing. An empty authorities list is the honest answer: authenticated, no role.

The role itself is a `MerchantRole` enum with a field initialiser defaulting to `MERCHANT`, so a client cannot choose its own permission level any more than it can choose its own id. Converting it to a String for the claim uses `.name()` rather than `.toString()` — they are identical for a plain enum, but `toString()` can be overridden by anyone editing the enum later while `name()` is guaranteed by the language. When a value drives permission checks, take the one that cannot change by accident.

### Splitting a path by HTTP method
Since Day 7, `/api/v1/merchants/**` was `permitAll` — meaning anyone on the internet could list, edit or delete every merchant. The reason was real (a merchant must exist before it can hold a key) but the fix was too broad: "signup must be open" got applied to the whole path.

The correction splits by method:

```java
.requestMatchers(HttpMethod.POST, "/api/v1/merchants").permitAll()
.requestMatchers("/api/v1/merchants/**").hasRole("ADMIN")
```

Two details. **Order is load-bearing** — Spring evaluates top to bottom and first match wins, so the POST rule must come first or the ADMIN rule swallows signup and the bootstrap problem returns. And the POST line has **no `/**`**: `/api/v1/merchants` matches that exact path only, while `/api/v1/merchants/**` matches it and everything beneath. Signup is one endpoint; the admin rule is a subtree.

### `ddl-auto: update` and the NOT NULL problem
Adding `role` as a `NOT NULL` column failed at startup: Postgres will not add one to a table that already has rows, because there is nothing to put in them. The Java-side default (`= MerchantRole.MERCHANT`) does not help — it only runs when a new object is constructed, never for rows already on disk.

The fix was three manual steps: add the column as nullable, `UPDATE` every existing row, restart so Hibernate can apply the constraint. In production this is one Flyway migration — versioned, committed, applied identically everywhere. `ddl-auto: update` is a learning convenience, and this is the moment its limits show.

### Two doors, and the trade-off between them
| | API key (`tk_`) | JWT |
|---|---|---|
| Who holds it | the merchant's server | a human at a dashboard |
| Lifetime | forever | one hour |
| Carries a role | no | yes |
| Verification | database lookup per request | local signature check |
| Revocable | yes, delete the row | no, must wait for expiry |

That last row is the honest cost and the standard interview follow-up. Stateless verification means there is no central place to declare a token dead. Short lifetimes are the mitigation; larger systems add refresh tokens or a revocation list, which reintroduces exactly the per-request state lookup that JWTs exist to avoid. It is a trade-off, not a free win.

### Two filters, two staleness guarantees
The same permission model behaves differently depending on which door a caller uses.

`ApiKeyFilter` reads the role from a **fresh database row** on every request, so demoting a merchant takes effect immediately. `JwtAuthFilter` reads it from the **token**, so a demotion changes nothing until that token expires — up to an hour later.

That is the revocation trade-off above, no longer an abstraction but a property of code in this repository.

### Why hashing the API keys is not symmetric
Day 7 left API keys in plain text, and BCrypt does not simply solve it.

Verifying an API key means first *finding* the merchant it belongs to. A hash cannot be indexed, so the only option would be pulling every merchant and BCrypt-comparing against each at ~100ms apiece. A thousand merchants and the gateway falls over.

Passwords escape this because login also sends an email: the email finds the row in one indexed query, and only then is a single hash comparison needed.

The real fix is a **lookup prefix** — store the key as `tk_live_<lookup>_<secret>`, index the lookup half in plain text to find the row in one query, and hash only the secret half. This is what Stripe does.

---

## Day 9 — Ownership: "is this your data?"

### The problem
Day 8 finished with two questions answered and one still open.

**Authentication** answers *who are you* — a signed token, a valid API key.
**Role authorization** answers *what kind of user are you* — MERCHANT or ADMIN.
**Ownership authorization** answers *is this record yours* — and nothing in the system asked it.

A merchant holding a completely legitimate token, with a correct MERCHANT role and a valid signature, could send `merchantId` in a payment body and file a transaction under someone else's account. Every check passed, because every check was about role.

The reads were worse. `GET /api/v1/payments/{id}` returned any payment to any authenticated caller. Sign up for a free account, get a token, start walking IDs: amounts, timing, volume, the whole book. The create hole was a data-integrity bug. The read hole was a breach.

### Unify the principal first
Nothing else could work until the two filters agreed on what identity means. `ApiKeyFilter` set the merchant's UUID as the principal; `JwtAuthFilter` set the email. So `getAuthentication().getName()` returned different shapes depending on which door the caller used, and any ownership comparison would have silently failed for every JWT caller — comparing an email address against a UUID.

Merchant ID wins, because emails change and IDs don't. `JwtService` gained `extractMerchantId`, reading a claim that had been sitting in every token since Day 8 and had never been read.

### Delete the field, don't validate it
The obvious fix for the create hole is an if-check: compare the body's `merchantId` against the caller and throw if they differ.

The better fix is to remove `merchantId` from `CreatePaymentRequest` entirely. The authenticated caller **is** the merchant — the server already knows. Asking the client to tell you, then verifying the answer, is work that doesn't need doing.

Same instinct as Day 3's server-controlled `id` and Day 6's DTO that structurally cannot carry `status`. Applied here to identity rather than to a field.

The difference shows up in the test. Send a forged `merchantId` now and the response is **200**, not 400 — Jackson looks for a field to bind that key to, finds none, and drops it. The request isn't rejected; it's unaffected. A validation check can be forgotten by the next endpoint or lost in a refactor. A field that doesn't exist can't be exploited by anyone, including future-me.

### `Authentication` as a method parameter
```java
public Payment create(@Valid @RequestBody CreatePaymentRequest request,
                      Authentication authentication) {
```
Spring MVC recognises the type and resolves it from the SecurityContext — the same context the filters wrote to milliseconds earlier. No annotation, no injection, no `SecurityContextHolder` call. Declare the parameter and it's there.

`getName()` returns the **principal**: the first argument the filters passed to `UsernamePasswordAuthenticationToken`. Which is exactly why unifying it had to come first.

### Why the controller reads it and the service doesn't
The identity arrives with the request, so the controller — whose job is HTTP concerns — pulls it out and hands the service a plain `String` and a `boolean`. The service then knows nothing about Spring Security, stays unit-testable without standing up a security context, and the Day 3 layering rule holds.

### 404, not 403
When a merchant asks for a payment that isn't theirs, there are two defensible answers.

**403 Forbidden** — "that exists, it's not yours." Accurate and easy to debug.

**404 Not Found** — "nothing here." A small lie, and the safer one.

A 403 *confirms the ID is real*, which is precisely what someone enumerating IDs wants to learn. A 404 is indistinguishable from a genuinely missing record, so walking IDs teaches them nothing.

Stripe returns 404. So does GitHub for private repositories — a repo you can't see looks like it doesn't exist rather than announcing itself.

The implementation detail that makes it work: **both throws use the identical message.** `"Payment not found: " + id` whether the row is missing or merely not yours. Change one of them to "not yours" and the whole protection is undone.

### The rule lives in one place
`getLedgerForPayment` calls `getById` and discards the result:

```java
public List<LedgerEntry> getLedgerForPayment(String paymentId, String callerMerchantId, boolean isAdmin) {
    getById(paymentId, callerMerchantId, isAdmin);
    return ledgerEntryRepository.findByPaymentId(paymentId);
}
```

It reads oddly and is deliberate: *check I'm allowed, then fetch.* The alternative is copying the ownership condition into a second method, and rules that live in two places drift apart.

This endpoint was also the quiet danger. Before Day 9 it went straight to `ledgerEntryRepository` and never touched the payments table — a `LedgerEntry` knows its `paymentId`, not its merchant, so it had no concept of ownership at all. Easy to secure the obvious endpoint and leave its neighbour open, because `/ledger` *reads* like it's about ledger entries rather than payments.

### Fetch-then-check versus scope-the-query
For a **single** resource, load it and then reject: `getById` fetches the payment, compares owners, throws if it isn't yours.

For a **collection**, checking after the fact doesn't work. You would load every payment in the database and filter in Java — slow, memory-hungry, and the data has already left the database before you decided the caller shouldn't have it.

Instead the query itself is scoped:

```java
public List<Payment> getAllForCaller(String callerMerchantId, boolean isAdmin) {
    if (isAdmin) {
        return paymentRepository.findAll();
    }
    return paymentRepository.findByMerchantId(callerMerchantId);
}
```

Two different queries, chosen by role, with no filtering step anywhere. The rows a merchant isn't allowed to see never load. That's the difference between an authorization *check* and an authorization *boundary*.

`findByMerchantId` is another derived query — the method name is the query, same trick as `findByPaymentId` on Day 5 and `findByEmail` on Day 8.

### Two `@GetMapping` annotations on one class
`@GetMapping` with no path maps to the class-level `/api/v1/payments`; `@GetMapping("/{id}")` maps to anything beneath it. Spring resolves by **pattern specificity**, so declaration order doesn't matter here.

Worth contrasting with `SecurityConfig`, where `authorizeHttpRequests` is **first-match-wins** and order is load-bearing. Two configuration systems in the same framework, two different resolution rules.

### Known limitation: no pagination
`findAll()` has no limit. Ten payments is fine; ten million would try to load every row into memory and serialise it.

Real APIs paginate — `GET /payments?page=0&size=20`. Spring Data supports it directly: change the return type to `Page<Payment>`, accept a `Pageable` parameter, and the framework generates the `LIMIT`/`OFFSET`. An interviewer who sees an unpaginated list endpoint will ask about it, and "I know, here's what it would take" is a much better answer than not having noticed.

### A debugging habit worth keeping
Twice during testing, a request that had worked minutes earlier returned 403, and both times the instinct was to suspect the new code. Both times the token had passed its one-hour expiry — once by 89 minutes.

On this API a sudden 403 means **check the token age first.** The code did not change between the two requests; the clock did.

---

## Day 10 — Idempotency and rate limiting with Redis

### The problem

A merchant's server sends `POST /api/v1/payments`. The payment is created, the ledger entries are written, the transaction commits — and the connection drops before the response gets back.

The merchant's server now knows nothing. Did it work? There is no way to tell from where it stands. So it does the correct thing and retries.

**The customer is charged twice.**

This is not a rare edge case. Timeouts happen constantly at scale, retrying is proper client behaviour, and a double charge is the most damaging bug a payment gateway can ship.

Note which HTTP method is involved. `GET`, `PUT` and `DELETE` are naturally safe to repeat — doing them twice has the same effect as once. That property is called **idempotent**. `POST` is the one that isn't, which is precisely why it needs help.

### What Redis is, and what it is not

An **in-memory key-value store**. You put a value under a name and get it back by that name. No tables, no columns, no joins, no SQL.

It is not a replacement for PostgreSQL:

| | PostgreSQL | Redis |
|---|---|---|
| Lives in | disk | RAM |
| Speed | milliseconds | microseconds |
| Structure | tables, relations, queries | keys and values |
| Survives a crash | yes | not by default |
| Good for | the truth | fast, short-lived facts |

Extending the restaurant analogy: **Postgres is the fridge** — everything real is kept there and losing it is a disaster. **Redis is the notepad by the till** where the head waiter scribbles *"table 5 already ordered the fish."* Instantly checkable, and if the notepad burns you can rebuild from the kitchen tickets — but you'd rather not.

Idempotency keys fit that shape exactly. They matter intensely for about 24 hours and then never again.

### TTL: storage that cleans itself

```
SETEX temp 10 "this dies soon"
TTL temp        → 7
GET temp        → (nil)   after ten seconds
```

Redis deleted it. No cron job, no cleanup script, no scheduled task. That property is the main reason idempotency keys live here rather than in Postgres, where expiring old rows would need a job somebody has to write, run and monitor.

### `SET ... NX` — the whole mechanism in one command

```
SET order123 "payment-abc" NX EX 86400   → OK
SET order123 "payment-abc" NX EX 86400   → (nil)
```

- **`NX`** — set only if the key does **N**ot e**X**ist
- **`EX 86400`** — expire in 24 hours

`OK` means *"you're the first, go ahead."* `nil` means *"someone already did this."* That is the duplicate detector, complete.

### Why not `EXISTS` then `SET`

The obvious implementation:

```java
if (redis.exists(key)) { return existing; }
redis.set(key, value);
createPayment();
```

This has a **race condition**. Two retries arrive in the same millisecond. Both run `exists`, both get "no", both proceed. **Two payments.** A duplicate-prevention system that fails under exactly the conditions it exists for.

`SET ... NX` performs the check and the write as **one atomic operation**. Redis executes commands one at a time, so there is no gap for a second request to slip into. Exactly one caller can receive `OK`.

"Check then act" is one of the most common shapes of real production bug, and learning to recognise it is worth more than the Redis syntax.

### The two-phase dance

When the first request arrives there is no payment ID yet, because the payment hasn't been created. So the reservation holds a placeholder:

1. **Reserve** — `SET key "IN_PROGRESS" NX EX 86400`
2. **Create the payment**
3. **Overwrite** the key with the real payment ID

A later retry does a `GET` and finds one of three things:

| Value | Meaning | Response |
|---|---|---|
| nothing | first time | create the payment |
| a payment ID | already done | return **that** payment |
| `IN_PROGRESS` | the original is still running | **409 Conflict** |

That third case is the in-flight window — a retry arriving milliseconds after the original, before it has finished. You cannot return a payment that does not exist yet, and you must not create a second one. **409** is the honest answer: *this conflicts with the current state; try again shortly.* Not 400, because the request is perfectly well-formed. Not 500, because nothing broke.

In practice the implementation reserves *first* and only investigates on failure, so the happy path is a single Redis round trip.

### The release, which is easy to forget

If payment creation throws, the reservation must be deleted. Otherwise the merchant is locked out of that idempotency key for 24 hours and can never retry a request that legitimately failed — a transient error turned permanent.

```java
try {
    Payment saved = paymentService.create(...);
    idempotencyService.storeResult(merchantId, key, saved.getId());
    return saved;
} catch (RuntimeException e) {
    idempotencyService.release(merchantId, key);
    throw e;
}
```

### Key design

Redis has one flat namespace. The universal convention is colons for hierarchy:

```
idem:ed82ce2a-e41a-4952-8dfd-d73abf2c9cd7:order-001
└─┬─┘└──────────────┬─────────────────┘└────┬────┘
prefix          merchant ID          client's key
```

**Scoping by merchant is not decoration.** Idempotency keys are chosen by clients. Two merchants could independently pick `order-1`, and without the merchant in the key, merchant B's payment would be silently blocked by merchant A's — a bug that would be almost impossible to reproduce.

The `idem:` prefix means `KEYS idem:*` shows every idempotency key while debugging without wading through everything else.

### Why the orchestration lives in the controller

After nine days the instinct is *"business logic belongs in the service."* Here it doesn't, for two reasons.

The honest one: idempotency is an HTTP-protocol concern. It's driven by a header and decides HTTP status codes. In production it would be a filter or interceptor — definitively the HTTP layer. Stripe treats it that way.

The one that would have caused a real bug: **Spring implements `@Transactional` with a proxy.** External callers hit the proxy, which opens a transaction, calls the real method and commits. But a call from one method to another *inside the same bean* goes straight to the real object and **bypasses the proxy entirely**.

So a `PaymentService.createIdempotent()` calling its own `create()` would run with no transaction at all. The payment would commit, and if a ledger write then failed there would be no rollback — a payment with no accounting, which is exactly what Day 5 existed to prevent. No error, no warning.

**Self-invocation defeats Spring's proxy-based annotations.** Worth carrying: it applies to `@Transactional`, `@Cacheable`, `@Async` and anything else built the same way.

### The durability trade-off

Redis is not durable by default. If it restarts and loses a key, a retry in that window sails through and creates a duplicate charge.

Some payment systems therefore store idempotency keys in the **database**, with a unique index, written inside the same transaction as the payment. That survives a crash and eliminates the window entirely, at the cost of extra latency on every request and a cleanup job for expired rows.

Redis is the industry-standard choice and the right one here. But it is a choice, and being able to say why you would choose otherwise is worth more than the implementation.

### A window that remains

Between the payment committing and `storeResult` running there is a gap of roughly a millisecond. Crash exactly there and the key stays `IN_PROGRESS` until its TTL expires, so retries get 409 rather than the payment. That is the honest failure mode of this design, and it is the same gap the database-backed approach closes.

### What the key does and does not check

Reuse a key with a *different body* and the original payment comes back — the new amount is ignored entirely. The key asserts *"this is the same operation"* and the server takes it at its word without inspecting the request.

Stripe goes further: it stores a fingerprint of the request and returns **422** if a key is reused with different content, on the grounds that you probably have a bug. Stricter and safer.

Either is defensible. It should be a decision rather than an accident.

---

## Rate limiting

### The problem

A public endpoint with no ceiling is an endpoint anyone can hammer. A buggy merchant integration stuck in a retry loop, a scraper, or an actual attacker all produce the same outcome: the database saturates and **every other merchant's requests start failing**. One caller degrades the service for everyone.

### Fixed-window counting

Count requests per merchant per minute; refuse past a threshold. The key encodes the window:

```
rate:ed82ce2a-e41a-4952-8dfd-d73abf2c9cd7:29771924
└─┬─┘└──────────── merchant ───────────┘└── minute ──┘
```

That last number is `System.currentTimeMillis() / 60000` — integer division giving a value that increments once a minute.

When the clock ticks over, **the key name changes**, so a fresh counter springs into existence and the old one expires by itself. There is no reset logic anywhere in the code. The key name does the work.

### `INCR`, and why the TTL is conditional

```java
Long count = redis.opsForValue().increment(key);
if (count != null && count == 1L) {
    redis.expire(key, WINDOW);
}
return count != null && count <= maxRequestsPerMinute;
```

`INCR` on a missing key treats it as 0, adds 1, and returns 1 — so there is no "create the counter" step. The first request creates it by incrementing it. And it is atomic, for the same reason `SET NX` is: read-then-write-back would let two simultaneous requests both see 19 and both write 20.

**The TTL is set only when the count is 1.** That is the first request in this window. Setting it on every request would keep pushing the expiry forward and the key would never die.

### This filter rejects, and that's new

`ApiKeyFilter` and `JwtAuthFilter` never refuse anything — they record identity and let `SecurityConfig` decide. `RateLimitFilter` enforces directly, because rate limiting is not a per-path rule; it applies to everyone equally.

```java
if (auth != null && !rateLimitService.isAllowed(auth.getName())) {
    response.setStatus(429);
    response.setContentType("application/json");
    response.getWriter().write("{\"error\":\"Rate limit exceeded. Try again shortly.\"}");
    return;                       // no filterChain.doFilter — request stops dead
}
```

**It writes the JSON by hand, and it has to.** `GlobalExceptionHandler` is a `@RestControllerAdvice` — it catches exceptions coming out of controllers, routed through the DispatcherServlet. A filter runs *before* the DispatcherServlet, so an exception thrown there never reaches that handler and produces a raw servlet error page instead.

**429 Too Many Requests** is the correct code. Not 403 — the caller is perfectly permitted. They are simply going too fast.

### `addFilterAfter`, and why order is load-bearing

```java
.addFilterBefore(apiKeyFilter, UsernamePasswordAuthenticationFilter.class)
.addFilterBefore(jwtAuthFilter, ApiKeyFilter.class)
.addFilterAfter(rateLimitFilter, ApiKeyFilter.class);
```

Rate limiting is per-merchant, so it needs `getAuthentication()` to already be populated. Place it before the auth filters and the SecurityContext is empty on every request, `auth` is null, the check is skipped, and **nothing is ever limited** — silently, with no error.

Final order: **JwtAuthFilter → ApiKeyFilter → RateLimitFilter → the rest of Spring's chain.**

### Known limitations

**Unauthenticated traffic wasn't limited at all** until Day 25. The filter guarded on `auth != null`, so someone brute-forcing `/auth/login` with bad passwords hit no ceiling. The fix is a second counter keyed on the client address: `CF-Connecting-IP` where present, falling back to `getRemoteAddr()`. Two things make it harder than it looks. Behind a proxy `getRemoteAddr()` is the *proxy*, so counting it would treat the whole internet as one client and lock everybody out after five attempts — a denial of service against yourself rather than a limiter. And `X-Forwarded-For`, the header most people reach for, is *appended* to, so its leftmost entry is whatever the caller claimed and is trivially forged; Cloudflare's `CF-Connecting-IP` is safe only because Cloudflare overwrites it. The limiter is therefore only as trustworthy as the proxy in front of it, which is written into the javadoc rather than hidden. It counts attempts rather than successes, because the filter runs before the controller and an attacker's requests all fail by definition.

**Fixed windows allow a boundary burst.** Twenty requests at 10:00:59 and twenty more at 10:01:00 is forty in two seconds, despite a limit of twenty per minute. Sliding-window algorithms fix this using Redis sorted sets, at meaningfully more complexity. Fixed window is what most systems ship; knowing *why* it is imperfect is the part worth having.

**There was no `Retry-After` header** until Day 25. A well-behaved API tells the client how long to wait, and this one said nothing — it now sends a seconds count, rounded up so it can never be zero.

### The pattern underneath both

Idempotency asks *"have I seen this key?"* Rate limiting asks *"how many times this minute?"* Different questions, identical ingredients: an **atomic Redis operation**, a **carefully designed key name**, and a **TTL doing the cleanup**.

That combination recurs everywhere — caching, distributed locks, session storage, deduplication, leaderboards. Learning it once here is worth considerably more than the two features it produced.

---

## Day 11 — Testing

### The problem

Every scenario in this project had been verified by hand in Postman. Login works. Ownership checks work. Idempotency works. All confirmed, all real.

None of it stays confirmed.

Refactor `SecurityConfig` next week, accidentally make `/api/v1/payments` public, and nothing says a word. You find out when a stranger reads someone's transaction history. The verification happened once, in a moment, and then decayed.

**A test is a claim made once that a machine re-checks forever.** That is the entire product. Finding bugs today is a side effect.

It is also the fastest signal an interviewer reads. Ten days of careful architecture with zero tests reads as someone who has not yet worked on a team.

### Why integration tests, not unit tests

The usual advice is a pyramid: many fast unit tests at the bottom, fewer integration tests above, a few end-to-end tests at the top. Sensible advice, and mostly wrong for this project.

Think about where the interesting behaviour actually lives here. A filter chain. Per-path rules evaluated first-match-wins. Ownership checks that depend on who authenticated. Idempotency that depends on Redis. Rate limiting that depends on a filter running *after* the auth filters.

A unit test of `PaymentService` with mocked repositories would pass happily while `SecurityConfig` was wide open — it never touches a filter. It would test the arithmetic and miss the entire security model.

So the tests go through the front door: real HTTP requests, the real filter chain, a real database. Precisely the Postman scenarios, made permanent.

### MockMvc

`MockMvc` sends requests through the full Spring stack **without opening a network port**. Filters run, the DispatcherServlet routes, controllers execute, services hit Postgres and Redis. Only the TCP layer is skipped.

Nineteen tests run in about twenty seconds. Each one by hand in Postman was a minute of clicking and pasting tokens.

```java
mockMvc.perform(get("/api/v1/payments/" + paymentId)
                .header("Authorization", "Bearer " + token))
        .andExpect(status().isNotFound());
```

That reads as the scenario it is.

### The four annotations

`@SpringBootTest` starts the **entire application** — every bean, every filter, both connections. If any bean cannot be constructed or any config is malformed, the test fails before a single line of test code runs.

`@AutoConfigureMockMvc` builds the `MockMvc` bean so it can be injected.

`@ActiveProfiles("test")` layers `application-test.yaml` on top of the main config. **This one line is the difference between a test suite and a data-loss incident** — without it, `ddl-auto: create-drop` would delete every merchant and payment in the real database.

`@Transactional` on a test class wraps each test in a transaction that is **rolled back afterwards**. A merchant created in one test does not exist in the next. Every test starts from the same state.

### The test profile

A Spring profile is a named set of config layered on top of `application.yaml`, not a replacement for it. Only the handful of things that differ get overridden.

```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/transakt_test
  jpa:
    hibernate:
      ddl-auto: create-drop
  data:
    redis:
      database: 1

ratelimit:
  requests-per-minute: 10000
```

**A separate database**, so a test cannot touch development data.

**`create-drop`** builds the schema from the entities at startup and drops it at the end. Every run begins from an empty, correctly-shaped database — no leftover rows, no "works on my machine because I happen to have that merchant". It doubles as a free schema check: broken entity mappings fail the run immediately.

**Redis database 1.** Redis ships with sixteen numbered databases sharing one server but with completely separate keyspaces. The application uses 0, tests use 1. Same process, no collision, no second install.

**A rate limit of 10,000**, because a test suite fires dozens of requests per second and would trip the real limit of 20 instantly — failing tests for entirely the wrong reason.

### Test isolation is per-store, not automatic

This is the part worth carrying to every future project.

`@Transactional` rolls back **Postgres**. It does nothing to **Redis**.

So an idempotency key written by one test is still sitting there when the next runs. A rate-limit counter survives. The database resets; the cache does not.

```java
@BeforeEach
void clearRedis() {
    redis.getConnectionFactory().getConnection().serverCommands().flushDb();
}
```

Anything outside the transaction manager — a cache, a message queue, a file on disk, an external API — needs cleaning up explicitly. The rollback is not a general-purpose reset button; it is a database feature that happens to be very convenient.

### Two actors in one test

Ownership is a claim about two people, so testing it requires being both.

```java
String alice = tokenFor(ALICE);
String paymentId = createPayment(alice, 50000);

String bob = tokenFor(BOB);

mockMvc.perform(get("/api/v1/payments/" + paymentId)
                .header("Authorization", "Bearer " + bob))
        .andExpect(status().isNotFound());
```

By hand that is two signups, two logins, copying two tokens, creating a payment, copying its ID, and swapping headers. Here it is six lines, and it runs in milliseconds every time the suite runs.

The mechanism that makes it possible:

```java
.andReturn().getResponse().getContentAsString()
```

`jsonPath` **checks** a value. `andReturn` **retrieves** one. You need the retrieved token and payment ID to build the *next* request — assertions alone cannot chain.

### `@TestPropertySource` and the context cache

Rate limiting needs a low limit to test, but the rest of the suite needs a high one. One annotation solves it:

```java
@TestPropertySource(properties = "ratelimit.requests-per-minute=5")
```

The cost is worth knowing. Spring **caches application contexts** and reuses them across test classes with identical configuration — which is why the second, third and fourth test classes start almost instantly. A property override makes the configuration different, so that class gets its own context and pays the startup cost again.

Fine for one class. Scatter overrides across twenty and the suite crawls.

### Naming tests as sentences

`paymentsAreClosedWithoutACredential`, not `testPayments1`.

When a test fails, the name is the first thing read, often in a CI log with no other context. It should say what broke, not what was called.

The four test classes read as a specification of the system:

- signup is open and never returns the password
- login with a wrong password is rejected
- login with an unknown email gives the identical message
- a merchant cannot read another merchant's payment
- the list endpoint is scoped to the caller
- `merchantId` in the body is ignored
- the same key twice returns the same payment
- two merchants can use the same key independently
- one merchant hitting the limit does not affect another

That list is more useful documentation than most README files.

### Testing a known limitation on purpose

```java
@Test
void aReusedKeyIgnoresADifferentBody() {
    String first = createPayment(token, "order-001", 50000);
    String second = createPayment(token, "order-001", 999999);
    assertThat(second).isEqualTo(first);
}
```

This asserts a **deliberate simplification**, not ideal behaviour. Stripe would return 422 here; this system returns the original payment and ignores the new amount.

Writing a test for a limitation is worth doing. If body fingerprinting is added later, this test fails — which forces the change to be noticed rather than sliding in unannounced. A test that encodes a decision is as valuable as one that encodes a requirement.

### The tests that matter most

The ones guarding failures that would be **silent** in production:

| Change | Consequence | Test that catches it |
|---|---|---|
| Delete `@JsonProperty(WRITE_ONLY)` | every password hash exposed on a public endpoint | signup never returns the password |
| Change one login error message | email enumeration | both failure paths, identical message |
| Add `merchantId` back to the DTO | payments filed under other accounts | `merchantId` in the body is ignored |
| Drop merchant from the idempotency key | two merchants collide on `order-1` | two merchants, same key, independently |
| Drop merchant from the rate key | the whole user base throttled as one bucket | one merchant's limit does not affect another |

Every one of those is a one-word change that looks harmless in a diff, and nearly impossible to catch by hand.

### `src/main` and `src/test` are separate worlds

A test class created under `src/main/java` fails with `cannot find symbol: class Test` — baffling, because the import is correct.

The reason: `spring-boot-starter-test` is declared with `<scope>test</scope>`, so it is on the classpath for `src/test` and **not** for `src/main`. They are separate compilation units with separate dependency sets. JUnit genuinely does not exist when compiling main.

Same for `application-test.yaml`. Placed under `src/main/resources` it still works — main resources are on the test classpath too — but it would also be packaged into the production JAR, shipping a config file pointing at `transakt_test` with a rate limit of 10,000. Not a bug today; a nasty one at the first deployment.

## Database migrations with Flyway

### The problem it solves

`ddl-auto: update` looks at your entities, looks at the database, and quietly builds whatever is
missing. Convenient — and unusable past a certain point:

- It refuses anything risky. Adding a NOT NULL column to a populated table just fails.
- It leaves no record. Nothing in the repo says how the schema reached its current shape.
- It can't be reviewed, and it can't be replayed on another machine.

Every hand-run `ALTER TABLE` in psql is a change that exists on exactly one laptop.

### How Flyway works

Numbered SQL files in `src/main/resources/db/migration`, named `V<n>__<description>.sql` — capital V,
**double** underscore. On startup Flyway compares them against a table it keeps in the database,
`flyway_schema_history`, and runs whatever hasn't run yet, in order.

Two consequences worth internalising:

- **Flyway runs inside the app, at startup.** A failed boot means no migration at all. There's no
  partial state to clean up.
- **Applied migrations are frozen.** Flyway stores a checksum of each file. Edit one after it's run
  and every later startup dies with a checksum mismatch. The schema is wrong? Write V3. Never touch V1.

### Baselining an existing database

A brand-new database starts at page one and runs everything. A database that already has tables
can't — V1 says "create these tables" and they exist.

`baseline-on-migrate: true` handles that: on a **non-empty** schema with no history table, Flyway
writes a baseline row at `baseline-version` and skips every migration at or below it.

The behaviour is conditional on emptiness, which means one config produces two outcomes:

| | dev `transakt` (had tables) | test `transakt_test` (empty) |
|---|---|---|
| baseline fires? | yes | no |
| V1 | skipped, logged as `BASELINE` | runs, logged as `SQL` |
| V2 | runs | runs |

**The test database is the only place V1 ever actually executes.** That makes `./mvnw test` the proof
that the migration is correct — and it's why the test DB has to be dropped and recreated first.
A leftover non-empty test schema would baseline, skip V1, and hand back a green suite that verified
nothing.

Hence `baseline-on-migrate: false` in the test profile. A test database has exactly one legitimate
starting state, so anything else should stop the build. General principle: a setting that makes an
unexpected state *recoverable* belongs in dev and does not belong in tests.

### `validate` mode

With Flyway owning construction, Hibernate switches to `ddl-auto: validate` — it compares entities
against the schema and refuses to start on a mismatch, but never builds anything. Two independent
things now have to agree before the app will run, which is the point.

### Indexes

Without an index, filtering by a column means reading every row (a sequential scan). The initial
dump contained no `CREATE INDEX` at all, so `findByMerchantId` and the ledger lookup were both
scanning full tables.

Not every column needs one. **A UNIQUE constraint already creates an index** — Postgres implements
uniqueness *using* one. `merchants.api_key` and `merchants.email` were already covered; adding
indexes there would have cost disk and write speed for nothing. Only plain non-unique columns you
filter on need a hand-written `CREATE INDEX`.

Indexes aren't free either: every INSERT now updates them too. The trade is worth it when reads
dominate writes, which is true for a payment list.

### Noted while reading the dump

`pg_dump` emitted no FOREIGN KEY constraints, and that's correct rather than a truncated file:
`Payment` holds `merchantId` and `LedgerEntry` holds `paymentId` as plain scalar columns, not
`@ManyToOne` associations. Hibernate only generates FKs for mapped object relationships. So the
database will not stop a payment from referencing a merchant that doesn't exist — the service layer
is the only thing enforcing that.

## Pagination

### The problem

An endpoint that returns "all the rows this caller owns" is fine until it isn't. At seven payments
nothing shows. At 100,000 it fails three ways simultaneously: Postgres builds the entire result set,
Hibernate materialises every row as a Java object in heap, and Jackson serialises the lot into one
response. A single request can take the app down.

The subtler problem is that the client has no way to ask for less. There's no vocabulary in the API
for "just the newest twenty."

### The three pieces

**`Pageable`** — an object meaning "page 0, 20 rows, sorted by createdAt descending." You never build
one by hand in a controller; Spring MVC resolves it from query parameters, the same mechanism that
resolves `Authentication` from the SecurityContext.

**`Page<T>`** — the rows *plus* metadata: total elements, total pages, whether this is the last one.
That metadata is what lets a UI render "showing 21–40 of 312."

**Repository support** — any derived query accepts a `Pageable` and returns a `Page`. Spring Data
rewrites the SQL. Confirmed in the logs:

```
where p1_0.merchant_id=? order by p1_0.created_at desc fetch first ? rows only
```

The `ORDER BY` comes from `@PageableDefault`, the `LIMIT` from the `Pageable`, and that `WHERE` is
exactly what `idx_payments_merchant_id` was built for.

### Why it's usually two queries

`Page` promises `getTotalElements()`, and a slice of 20 rows cannot know the total. So Spring Data
fires a second query: `SELECT count(*) FROM payments WHERE merchant_id = ?`.

It's smarter than always doing it — on the first page, if fewer rows come back than the page size, the
total is already known and the count is skipped. If you never need totals, `Slice<T>` does one query,
fetching size+1 rows and inferring "there's more" from whether the extra row exists.

### Offset pagination has a ceiling

`OFFSET 100000` makes Postgres walk and discard a hundred thousand rows before returning anything.
Offset degrades with depth, which is why Stripe uses cursors (`starting_after=<id>`) instead. At small
scale offset is the right call — but knowing *why* the large APIs don't use it is the half that matters
in an interview.

### Cap the page size

Spring's default is 20 per page with **no upper bound**. Without `max-page-size`, `?size=999999` is a
supported request and you're back to the original problem, except now it looks like a feature. Stripe
allows 1–100; GitHub allows 1–100. One config line is the difference between pagination as a protection
and pagination as a suggestion.

### Don't publish a framework's internals

Returning `Page` directly serialises `PageImpl` — its `size`, `number` and `sort` appear at the top
level *and* again inside a `pageable` blob, alongside `unpaged`, `paged` and `offset`. Spring logs a
warning about this, and the warning is the real point: that shape is an implementation detail, so a
library refactor would change your public JSON.

`@EnableSpringDataWebSupport(pageSerializationMode = VIA_DTO)` produces a deliberate shape instead:

```json
{ "content": [ ... ], "page": { "size": 20, "number": 0, "totalElements": 7, "totalPages": 1 } }
```

Same information, none of the internals, and a contract that won't move underneath you.

---

## Hashing a credential that has no username

### Why the obvious approach fails

Passwords are hashed with BCrypt. The natural instinct is to do the same to API keys. It doesn't work,
and the reason is worth understanding properly.

BCrypt is **salted** — hash the same input twice and you get two different strings. That's fine for
passwords because you know *who* is logging in: the email finds exactly one row, and `matches()`
compares the attempt against that row's stored hash.

An API key has no email. **The key is the identity.** To find the merchant you would have to
BCrypt-compare the incoming key against every row in the table — one deliberately-slow hash per
merchant, per request. At a thousand merchants that's a dead API.

### The lookup prefix

The fix is to make the key structured, so part of it is safe to store in the clear:

```
tk_8e4a5...(example)
└prefix┘└──────── secret ─────────┘
```

Two columns replace one:

- **`api_key_prefix`** — stored plainly, indexed, unique. Not a secret. It identifies *which* merchant
  without proving anything.
- **`api_key_hash`** — SHA-256 of the whole key. This is what actually authenticates.

Authentication becomes one indexed lookup on the prefix, then one hash comparison against that single
row. Constant time regardless of table size. This is exactly why Stripe's `sk_live_...` and GitHub's
`ghp_...` keys look the way they do.

Failing at either step returns the same answer — no distinction between "no such prefix" and "wrong
secret," for the same reason ownership failures return 404 rather than 403.

### SHA-256, not BCrypt

Slow hashing exists because humans choose guessable passwords; the cost per attempt is what makes a
leaked hash impractical to brute-force. A 256-bit random key isn't guessable at any hash speed. BCrypt
here would add tens of milliseconds to every single API request to defend against an attack that cannot
happen.

Two details in the implementation:

- **Lowercase hex.** `HexFormat.of().formatHex()` matches what Postgres's `encode(..., 'hex')` wrote
  during the backfill. Uppercase would compare unequal against every migrated row.
- **`MessageDigest.isEqual`, not `String.equals`.** `equals` returns at the first differing byte, so
  response time technically leaks how many leading characters were correct. Barely exploitable over a
  network, universally done anyway.

### Expand and contract

Changing a live schema in one step means a moment where the code and the database disagree. The
alternative is four steps:

1. **Expand** — add the new columns, nullable, and backfill them.
2. **Dual-write** — start populating them on every write.
3. **Switch readers** — point the code at the new columns.
4. **Contract** — enforce NOT NULL, drop the old column.

Between 1 and 4 the database supports both shapes, so nothing is ever in a state where a rollback loses
data. The only irreversible step is last and isolated.

Two orderings matter and both are easy to get backwards:

**Writers before readers.** Switch the reader first and any row created in between has a plaintext key
but no hash — a merchant who cannot authenticate at all.

**NOT NULL belongs to contract, not expand.** They're the same two statements either way. In the expand
phase the entity doesn't map the columns yet, so Hibernate's INSERT omits them, Postgres writes NULL,
and every signup fails.

### Showing a secret exactly once

After the plaintext column is dropped, the key exists nowhere — which means the merchant has to be
shown it at creation or never.

`@Transient` on the field does this: Hibernate ignores it entirely, but it remains a normal Java field,
so the service can set it and Jackson still serialises it. Fetch that merchant tomorrow and `apiKey`
comes back null — not a bug, just the truth.

**One trap.** `SimpleJpaRepository.save()` calls `em.persist()` for new entities and `em.merge()`
otherwise, and "new" means the ID is null. If your service assigns the ID itself, `save()` merges —
which copies only *persistent* state onto a fresh managed instance and returns **that**. `@Transient`
fields don't survive the crossing. So this:

```java
return merchantRepository.save(merchant);   // apiKey is null on the way out
```

has to become:

```java
Merchant saved = merchantRepository.save(merchant);
saved.setApiKey(apiKey);
return saved;
```

Invisible while `apiKey` was a mapped column. Making it `@Transient` is what exposed it.---

## Day 13 — Containers

### The problem

Running Transakt required three things to be true about the machine before a single line of code
executed: Postgres.app started, `redis-server` alive in its own terminal tab, and `JAVA_HOME` pointing
at temurin-21 rather than whatever JDK the shell picked up.

None of those is in the repository. All of them are in my head. Hand the repo to someone else and the
first thing they get is a stack trace, followed by a conversation.

"Works on my machine" is not a property of the code. It is a property of the machine.

There is a second reason, and it is the one that actually forced the work: a hosting platform does not
run your source. It runs an image. Day 14 is impossible without Day 13.

### Image versus container

An **image** is a read-only template — a filesystem plus the instruction for what to run. A
**container** is one running instance of it.

The relationship is class-to-object. One image, many containers, and none of them should hold state
that matters, because containers are meant to be disposable. Anything you cannot afford to lose goes
in a volume or a database, not in the container's filesystem.

### Multi-stage builds

The `Dockerfile` has two `FROM` lines:

```dockerfile
FROM maven:3.9-eclipse-temurin-21 AS build
# ... compile the jar ...

FROM eclipse-temurin:21-jre
COPY --from=build /app/target/*.jar app.jar
```

The build needs Maven, a full JDK, and roughly two hundred megabytes of downloaded dependencies. The
runtime needs a JRE and one jar file. `COPY --from=build` reaches into the first stage, takes the one
artifact that matters, and leaves everything else behind — the compiler, the package manager, the
dependency cache, the source code.

Two reasons this matters beyond image size. A smaller image pulls and starts faster, which is felt on
every deploy. And a production container that contains a compiler and a package manager is a
container where an attacker who gets a foothold has tools to work with.

`-DskipTests` in the build stage is deliberate: the tests need Postgres and Redis, and neither exists
during an image build. Tests belong in CI, before the image is built.

### Layer caching, and why instruction order is a design decision

Docker caches the result of each instruction. When you rebuild, it reuses cached layers until it hits
the first instruction whose inputs changed — and then it re-runs that one **and everything below it**.

So this order is wrong:

```dockerfile
COPY . .
RUN mvn dependency:go-offline
```

Change one character of one Java file and `COPY . .` is invalidated, so the dependency download runs
again. Every build. For a one-line edit.

And this order is right:

```dockerfile
COPY pom.xml .
RUN mvn dependency:go-offline
COPY src ./src
RUN mvn package -DskipTests
```

`pom.xml` only changes when dependencies change, so the download layer stays cached across every code
edit. It took 154.9 seconds the first time and zero on every rebuild since.

The general rule: **order Dockerfile instructions from least-frequently-changed to
most-frequently-changed.** It is the highest-leverage decision in the file, and it looks like
formatting.

### The build context

Before running a single instruction, Docker packages up the directory you point it at and ships the
whole thing to the daemon. That is the **build context**.

Without a `.dockerignore`, that means uploading `target/` (every compiled class), `.git/` (the entire
project history), and `.idea/` — on every build — so that the Dockerfile can ignore them.

```
target/
.git/
.idea/
*.iml
.DS_Store
docs/
```

Same idea as `.gitignore`, different consumer.

### Compose: service names are hostnames

`docker-compose.yml` puts three services on a shared network, and **the service name is its
hostname**. The app reaches Postgres at `postgres`, not at an IP address and not at `localhost`.

That last point is where almost everyone gets caught. **Inside a container, `localhost` means that
container.** Not the host machine, not the other containers. An app container looking for Postgres on
`localhost:5432` is looking inside itself, finding nothing, and reporting connection refused —
which is exactly the error you would get if Postgres were down, so the message points the wrong way.

Which is also why every address had to become `${DB_HOST:localhost}` rather than a literal. Same code,
different neighbours.

### `depends_on` is not readiness

```yaml
depends_on:
  postgres:
    condition: service_healthy
```

`depends_on` on its own waits for the container to **exist**. It does not wait for Postgres to finish
initialising and start accepting connections — which takes several seconds on first run, while this
app boots in three.

So without a healthcheck the app wins that race routinely, fails to connect, and exits. Intermittently.
Which is the worst kind, because it works often enough to look like a fluke.

A healthcheck plus `condition: service_healthy` makes the dependency real: compose runs `pg_isready`
until it passes, and only then starts the app.

**"It exists" and "it's ready" are different claims,** and orchestration tools distinguish them for
this reason. Kubernetes has the same split — liveness versus readiness probes.

### Volumes are a statement about what matters

Postgres gets a named volume. Redis deliberately does not.

That is not an oversight, it is the Day 10 design restated in infrastructure: Postgres holds the truth
and losing it is a disaster; Redis holds facts that expire on their own and losing them costs a rate
window and a day of idempotency keys. If the data is supposed to vanish anyway, persisting it across
container restarts is work with no payoff.

### Publishing ports is opt-in

Only the app publishes 8080. Postgres and Redis are reachable from other containers on the compose
network and invisible from the host.

Two benefits. Nothing on my laptop can accidentally connect to the containerised database instead of
the real one. And 5432 stays free for Postgres.app, which is still running.

Default-closed, same instinct as Spring Security.

### What the first containerised run actually proved

```
Successfully applied 4 migrations to schema "public", now at version v4
Started TransaktApplication in 4.43 seconds
```

That Postgres container had existed for eleven seconds and had never seen this project. V1 through V4
ran as real SQL — no baselining, no shortcuts — and the schema arrived correct on infrastructure
nobody had configured.

That is Day 12a's argument, demonstrated rather than asserted. Before Flyway, standing up a new
database meant either `ddl-auto` guessing or someone running SQL by hand. Now it is a side effect of
starting the app.

---

## Day 14 — Deployment

### The problem

Fourteen days of architecture that only runs on one laptop is, from the outside, indistinguishable
from fourteen days of nothing. Everything before this point was a claim. A URL is evidence.

### One artifact, three environments

Every external address in `application.yaml` is now `${VAR:sensible-default}` — database host, name,
user, password; Redis host, port, password; the HTTP port; the JWT secret; the rate limit.

The same jar and the same image run on a MacBook, inside docker-compose, and in Singapore. Only the
environment differs.

The defaults are the part worth explaining. They are not laziness — they are what keeps local
development at zero setup. With nothing set at all, the app looks for Postgres and Redis on localhost,
which is exactly where they are on this machine. Compose overrides the hosts with service names.
Render overrides them with managed hostnames.

Notice what is **absent**: there is no `application-prod.yaml`, and nothing in the code branches on an
environment name. A production profile would be a fourth thing to keep in sync, and every value it
would hold is already a variable. The Twelve-Factor App phrasing for this is "store config in the
environment" — the reason being that config varies between deploys while code does not, so anything
that varies should not be baked into the artifact.

### The platform chooses the port

```yaml
server:
  port: ${PORT:8080}
```

Top level, column zero, a sibling of `spring:` — not nested under it, which is easy to get wrong
because almost everything else is.

The host decides which port to route traffic to and passes it in as an environment variable. Binding a
hardcoded 8080 is a contract the platform never agreed to. This is standard across Render, Heroku,
Cloud Run and Fly, and it is a one-line change that is invisible until the day it isn't.

### Internal and external hostnames

Managed databases hand you two addresses, and the difference is not cosmetic.

| | Internal | External |
|---|---|---|
| Shape | `dpg-xxxxx` | `dpg-xxxxx.singapore-postgres.render.com` |
| Reachable from | inside the provider's network | anywhere |
| TLS | not needed | required |
| Latency | same datacentre | over the internet |

Use the internal one whenever both ends are on the same platform. The traffic never touches the public
internet, so there is nothing to encrypt and nothing exposed.

The catch that dictates architecture: **private networking is per-region.** An internal hostname
resolves only from inside the region it lives in. All three Transakt services are in Singapore for
that reason, not for latency.

### Valkey

Render's Key Value store runs **Valkey 8**, not Redis. Valkey is the fork that appeared after Redis
Ltd. changed the licence in 2024 — the Linux Foundation adopted the last open-source commit and
development continued from there. AWS, Google and Oracle went the same way.

Practically: it speaks the same wire protocol, so Lettuce and Spring Data Redis needed no change at
all. Worth knowing the name exists, because a dashboard saying "Valkey" when your dependency says
"redis" looks alarming for a moment.

### What "free" actually costs

Two properties of the free tier that are better stated than discovered.

**The web service spins down after fifteen minutes idle.** The first request afterwards has to start a
container from cold. Render advertises around fifty seconds; a measured cold start here took **over two
minutes**. That is fine for a portfolio link and unusable for anything real — but only if you say so
when you share it, otherwise the reviewer's first impression is that your API is broken.

**The managed Postgres expires thirty days after creation**, with a fourteen-day grace period and then
permanent deletion. This matters much less than it sounds, and the reason is Flyway: the schema
rebuilds itself from four files on any empty database, so the loss is demo data rather than capability.
That is a concrete return on Day 12a that would have been an abstract argument otherwise.

### Defaults are not decisions

The managed Postgres shipped with an inbound rule of `0.0.0.0/0` — accepting connections from the
entire internet with only a password in front of it. The Key Value store, from the same provider, ships
blocking all external traffic.

Same platform, opposite postures, neither of them chosen by me.

The lesson generalises past this provider: **a default is what the vendor found convenient, not what
your system needs.** Anything security-relevant is worth reading once and deciding about deliberately,
even if the decision is to keep it.

---

## A startup hook is not free

This is the most expensive thing I learned in fourteen days, and it is six lines long.

```java
@Bean
CommandLineRunner redisCheck(StringRedisTemplate redis) {
    return args -> {
        redis.opsForValue().set("startup-check", "ok");
        System.out.println(">>> Redis says: " + redis.opsForValue().get("startup-check"));
    };
}
```

Written on Day 13 to confirm the compose wiring worked. It printed `>>> Redis says: ok`, did its job,
and stayed in the file.

### When a runner actually runs

`SpringApplication.run` does roughly this, in order:

1. create the context and register every bean
2. **refresh** the context — build all singletons, start embedded Tomcat, bind the port
3. **`callRunners`** — invoke every `CommandLineRunner` and `ApplicationRunner`

Step 3 is last. By the time a runner executes, the application is completely up: migrations applied,
connection pool built, Tomcat listening.

And if a runner throws, `SpringApplication` calls `handleRunFailure` — which logs
`Application run failed`, **closes the context**, and rethrows so the JVM exits non-zero.

### Why that ordering is the trap

On Render, with no Redis, every deploy went like this:

- the image built ✓
- the container started ✓
- Postgres connected ✓
- Flyway applied V1–V4 ✓
- Tomcat bound the port ✓
- the runner threw ✗
- the context closed, exit 1

**Everything succeeded and then the process died anyway.** The platform reported "Exited with status 1
while running your code", which is true and useless. Nothing upstream looked wrong because nothing
upstream *was* wrong.

Three days went into ports, build contexts and database configuration on a failure that had already
passed all of those.

### The real lesson

Debug scaffolding that touches an external service is not neutral. It **converts an optional dependency
into a hard startup requirement.**

Redis is optional for booting this application by design — Lettuce connects lazily, `/health` never
touches it, and an app that can start and report itself unhealthy is more useful than one that
crash-loops. That runner silently revoked that property, and nothing in the code said so.

Worth carrying:

- **A runner is production code.** It runs on every start, in every environment, forever.
- **If a startup check must exist, it must not be fatal.** Catch, log a warning, carry on. Or better,
  make it a health indicator, which is the thing designed for reporting "this dependency is down"
  without taking the process with it.
- **`@PostConstruct` is worse, not better.** It runs during bean creation, inside the refresh — so a
  throw there fails the context even earlier, with the same result and less log to read.

---

## Reading a failure you weren't there for

Local debugging has a debugger, breakpoints and the ability to try again instantly. A failing deploy
has a log file and a five-minute feedback loop. Different skill, and this week was the first real
practice at it.

### The platform's error message is a wrapper

`Exited with status 1 while running your code` describes what the operating system observed. It
contains no cause and never will. Neither does `Build failed` or `Deploy failed`.

The cause is in the application log, always. The platform message tells you *which* log to open, and
nothing more.

### Read a stack trace bottom-up

A Spring failure produces sixty lines of framework plumbing above the one line that matters. The
convention is that each `Caused by:` unwraps one layer, so the **last** one is the root cause:

```
Caused by: io.lettuce.core.RedisConnectionException: Unable to connect to localhost:6379
Caused by: io.netty.channel.AbstractChannel$AnnotatedConnectException: Connection refused
Caused by: java.net.ConnectException: Connection refused
```

Read upward from the bottom: a raw TCP connect was refused → Netty wrapped it and named the address →
Lettuce wrapped that and named the subsystem. The bottom line is what happened; the ones above are
increasingly abstract descriptions of it.

### Search the log, don't scroll it

A deploy log is mostly Maven downloading dependencies. Scrolling it is a waste of a five-minute
feedback loop.

Two searches find the answer almost every time:

1. **`ERROR`** — locates the failure and its timestamp
2. **`Caused by`** — extracts the root cause chain directly, skipping the plumbing

That is the difference between reading a log and searching one, and it took twenty minutes of scrolling
to learn.

### Two doors failing identically points downstream of both

Once the app was finally running, every authenticated endpoint returned an empty-bodied 403 — with a
freshly minted JWT **and** with a freshly created API key.

Two completely separate credential paths failing in exactly the same way is not two coincidences. It is
one fault located *after* both of them. That reframing is what turned an open-ended "authentication is
broken" into a specific question about what runs next in the chain — which was `RateLimitFilter`,
reaching for a Redis that did not exist yet.

**Testing both paths separately is a bisection tool.** If one had worked, the fault was in the other;
both failing meant it was downstream. Either answer halves the search.

### A signal that carries two meanings proves neither

Those 403s came with a `Set-Cookie: JSESSIONID`, and I read that as proof the request had arrived
unauthenticated — Spring Security creating a session while saving the request for a post-login
redirect.

It is not proof. In Spring Security 6 the SecurityContext is also persisted to a session when a filter
**successfully sets** an Authentication, unless the config is explicitly stateless. The cookie appears
either way.

I spent twenty minutes reasoning from it in the wrong direction. The log settled it in ten seconds.

**Before drawing a conclusion from a signal, ask what else could produce it.** If the answer is "the
opposite thing," it is not evidence.

### The assumption cost more than the bug

The bug was six lines and would have taken an hour to find had I been looking in the right place.

I was not looking in the right place because my own notes said the app boots fine without Redis. So the
stuck Redis instance and the failing deploy were filed as *two independent problems*, and I debugged
the second one for three days.

**A wrong assumption does not slow you down — it points you somewhere else entirely.** The mitigation
is cheap and I did not do it: when several things fail at once, check whether they are actually one
thing before treating them separately.

---

## Fail open or fail closed

Left over from Day 14, and worth thinking through properly rather than discovering by accident.

When Redis was unreachable, authenticated requests returned an **empty-bodied 403**. Not a 500, not a
deliberate 503 — 403, with no body, which is the same thing a permissions failure returns. Something in
the chain catches the `RedisConnectionException` and converts it, and that behaviour was never chosen.

Which raises the actual question: **when the store behind a control is down, should the control let
requests through or turn them away?**

**Fail closed** — reject everything. Safe in the sense that the guarantee is never violated. But it
converts a Redis outage into a total outage, and Redis is the least durable component in the system.
The control designed to protect availability becomes the thing that destroys it.

**Fail open** — allow everything, log loudly. The service stays up. But the ceiling disappears at
exactly the moment the system is already unhealthy, which is when a retry storm is most likely.

For **rate limiting**, fail open is the usual answer. The limiter exists to protect against
degradation, and taking the whole API down is a worse degradation than any it prevents. Cloudflare and
most CDNs behave this way.

For **idempotency**, the calculation inverts. Failing open means a retry creates a second payment, and
a customer is charged twice. That is not a degradation, it is the exact harm the feature exists to
prevent. Here failing closed — refuse the write, tell the client to retry later — is the correct trade,
and it is the argument for storing idempotency keys in Postgres with a unique index rather than in
Redis at all: the guarantee then lives in the same transaction as the payment and cannot fail
separately from it.

**Same infrastructure, same failure, opposite correct answers.** The deciding question is not "how do I
handle the error" but "what is the worst thing that happens if this control silently stops working" —
and for these two features, those answers are nothing alike.

## Why a slow call must never sit inside a transaction

### The restaurant version

The fridge is PostgreSQL. There are only so many keys to it, and the kitchen
shares them — that set of keys is the connection pool.

The chef needs to phone an outside supplier before finishing an order. The wrong
way: take a fridge key, phone the supplier, stand there on hold for ten minutes,
and only then open the fridge. The key is in the chef's pocket the whole time.
Nobody else can get into the fridge. It doesn't matter that the fridge is fine
and nobody is using it. The key is gone.

Multiply that by every order arriving at once, and the kitchen stops. Not because
the fridge failed, but because every key is in somebody's pocket, out on a phone
call.

The right way: take a key, write the order slip, hand the key back. Go make the
call. Come back, take a key again, record the outcome. The phone call takes just
as long, but the fridge stays available throughout.

### The technical version

A `@Transactional` method holds a database connection from the moment it starts
until it commits or rolls back. HikariCP hands out a fixed number of these. The
number is small on purpose, because each one costs the database memory and a
backend process.

If an HTTP call to a bank lives inside that method, connection hold time becomes
`database work + network round trip`, where the second term is orders of
magnitude larger and entirely outside your control. The bank being slow becomes
your database being unavailable. The failure spreads to endpoints that never
touch payments, which makes it genuinely confusing to diagnose.

So: split the work. Commit what you know. Make the call with no connection held.
Open a second transaction to record what came back.

### What splitting costs you

Atomicity was doing real work before, and now it isn't. One transaction meant the
payment either fully existed or fully didn't. Two transactions means there is an
observable middle: a row sitting at PENDING with no outcome recorded.

That gap is not a bug you can close by rearranging the code. It's the price of
not blocking, and every real payment system pays it. The standard answer is a
reconciliation job: a scheduled sweep that finds payments stuck at PENDING past
some age, asks the bank what actually happened, and settles them. Transakt does
not have one yet.

This is also the honest motivation for Kafka. Once you accept that the outcome
arrives separately from the request, publishing an event and letting a consumer
handle settlement stops being architecture cosplay and starts being the obvious
shape of the problem.

## Three things you can know, and the fourth you can't

When a payment gateway calls a bank, there are four possible worlds and you can only
ever distinguish three of them from where you're standing.

1. **The call succeeded and the bank approved.** You have a response. Settle it.
2. **The call succeeded and the bank declined.** You have a response. Settle it.
3. **The call never left.** Connection refused, DNS failure, nothing sent. Nothing
   happened at the bank.
4. **The call left and the answer never came back.** Timeout, reset, your process
   died mid-flight. The bank may have approved and charged the customer. You have
   no idea.

From inside your own code, 3 and 4 look **identical**. Both are an exception thrown
by an HTTP client. There is no flag that says "this one reached them."

That's the whole reason reconciliation exists. You cannot tell 3 from 4 locally, so
you must ask the only party who can: the bank. Which means the payment needs a
reference the bank will recognise, and that reference has to be written down *before*
the call, because after the call is exactly when you might not get the chance.

### Why this rules out the tempting shortcut

The tempting shortcut is to catch the exception and mark the payment failed. It
tidies up nicely: no stuck rows, no sweeper, merchant gets a clean answer.

It's also the single most expensive bug a gateway can have. In world 4 you have just
told a merchant the payment failed while the money has left the cardholder's account.
The merchant doesn't ship. The customer is charged. Nobody in the system knows.

Leaving the payment `PENDING` is uglier and correct. `PENDING` is not "we haven't
tried yet." It means **the outcome is not known**, which is precisely true whether
you haven't called yet or the call blew up. That's why no fourth status was needed —
the state already existed and already meant the right thing.

### The restaurant version

The chef phones the supplier and the line drops mid-sentence. Did the order go
through or not? You cannot tell from your end. The phone gives you the same dead
tone either way.

Writing "cancelled" on the slip is the shortcut, and it's how you end up with a
delivery arriving for an order you told everyone wasn't placed. The slip stays on
the rail, unmarked, until someone phones back and asks.

Which only works if the slip has an order number the supplier can look up — written
when the order was raised, not when the call was made.

### What reconciliation is, in general

A scheduled process that finds work in an unresolved state, asks an authoritative
external system what actually happened, and moves the work to a resolved state.

Three properties worth remembering:

- **It must be idempotent.** It runs every minute, forever. Running twice on the same
  row must be harmless.
- **It must tolerate "I don't know."** If the authoritative system can't answer, the
  correct action is to change nothing and try again later. A reconciler that forces
  a resolution on every pass isn't reconciling, it's guessing on a schedule.
- **It must not be a second implementation.** It reconstructs the missing input and
  calls the same settlement code the normal path calls. The moment there are two
  places that write ledger entries, you have two definitions of what settling means.

## Testing that nothing happened

Most tests assert that an action produced a result. Occasionally the correct behaviour
*is* inaction, and those tests are written differently.

The reconciler, asked about a payment the bank has no record of, must do nothing. Not
"handle it gracefully" — nothing. Status untouched, no ledger rows, no side effects.

The naive version of that test passes against code that is badly broken:

```java
// Useless.
reconciler.reconcileStrandedPayments();   // no exception thrown, test passes
```

That would pass against a reconciler that deleted the payment, marked it FAILED, wrote
ledger entries, or emailed the merchant. "Nothing crashed" is not "nothing happened."

The real version asserts positively about each absence:

```java
assertThat(settled).isZero();                                   // it decided nothing
assertThat(after.getStatus()).isEqualTo(PaymentStatus.PENDING);  // it changed nothing
assertThat(ledgerEntryRepository.findByPaymentId(id)).isEmpty(); // it wrote nothing
```

Three assertions where the naive version had zero. The rule: for an inaction test,
enumerate what the code *could* have touched and assert each one is untouched.

### Why this particular one earns its place

Every test costs something to maintain, so a test asserting nothing happens needs a
reason. This one has the strongest kind: it guards the change someone will genuinely
want to make.

Stuck PENDING rows look like mess. The obvious tidy-up is to close them as FAILED —
the bank has no record, so surely nothing happened. In a code review that reads as
housekeeping. It is in fact the most expensive bug a gateway can ship, because "the
bank has no record" and "the bank's lookup failed transiently" are indistinguishable
from the outside, and the second one means the customer has already been charged.

The test converts that review-approved improvement into a red build. That is the whole
return on it.

### The general shape

Tests worth having are the ones guarding failures that would otherwise be **silent**.
This project's existing examples all fit: removing `@JsonProperty(WRITE_ONLY)` from a
password field, changing one login error message and reopening email enumeration,
dropping the merchant id out of a rate-limit key. Each is a small change that looks
fine in a diff and breaks something serious at runtime.

"Do nothing when you don't know" belongs on that list. It looks like an omission, and
it's a decision.

### A note on shared test state

`FakeBankClient` is one bean shared by every test in the context, and the map it uses
to remember decisions survives between them. One test primes it; another needs it
empty. Without a `@BeforeEach` reset, whichever runs second inherits the first's state
and passes or fails on ordering.

This is the same lesson as `flushDb()` on the Redis tests, and worth generalising:
**test isolation is per-store, and a field on a singleton bean is a store.** `@Transactional`
rolls back Postgres. It does not roll back Redis, and it does not roll back a
`ConcurrentHashMap` living in a Spring bean.

## Why the webhook is a consumer and not a method call

When a payment settles, the merchant needs to know. The obvious implementation is
to POST to their URL right there in `settle`.

Don't.

### The restaurant version

A customer's order is ready. The kitchen also has to phone the customer's office
to tell them. If the chef makes that call personally, standing at the pass, then a
customer whose office phone rings out has stopped the entire kitchen. Every other
order waits behind a phone call that has nothing to do with them.

You hand the message to someone whose job is making phone calls. The kitchen keeps
cooking. If the office doesn't answer, that's the caller's problem to retry, not
the kitchen's problem to wait on.

### The technical version

A merchant's webhook endpoint is a third party. It can be slow, down, or return
garbage, and none of that is under your control. Calling it inline means:

- The payment request holds a thread until the merchant's server responds.
- A slow merchant makes your API slow for that merchant's own payments.
- If the POST fails, you're stuck: you can't fail the payment (it succeeded), and
  you have nowhere to put the fact that delivery didn't happen.

Publishing an event and letting a consumer deliver it fixes all three. The payment
path ends when the event row commits. Delivery happens on a consumer thread, at
its own pace, with its own failure handling.

### Retries and the dead letter

`DefaultErrorHandler` with a `FixedBackOff` retries a failed delivery a fixed
number of times, then hands the record to a `DeadLetterPublishingRecoverer` which
republishes it to `payment.settled-dlt`.

Two properties matter and they pull in opposite directions.

**Retries must be bounded.** Kafka delivers records in a partition in order. If
one record retries forever, everything behind it waits. A single permanently
broken merchant would stop deliveries for every other merchant on that partition.

**Failures must not be dropped.** Giving up silently means a merchant is never
told about a payment and nobody knows.

The dead-letter topic satisfies both. Give up after three attempts so the
partition moves on, but give up *into a place you can look at*. A DLT with records
in it is an alert. A DLT you can replay is a recovery plan.

### What this doesn't solve

The consumer is at-least-once. If delivery succeeds but the offset commit fails,
the same webhook is sent again. Real gateways handle this by including an event id
the merchant can deduplicate on — Stripe does exactly this, and it's the same
reasoning behind idempotency keys on the inbound side. Transakt doesn't yet.

Also worth naming: adding a consumer to the same application is a stepping stone,
not a destination. In production, webhook delivery would be its own deployable
service consuming the same topic. The event boundary is what makes that a
deployment change rather than a rewrite.

## Why the database could move in twenty minutes

On Day 23 this project changed database providers. Total work: five environment variables, one
line of YAML, one redeploy. No export, no import, no downtime worth the name.

That is not because the move was trivial. It is because three decisions made earlier had already
paid for it, and none of them looked like they were about database migration at the time.

### The schema was never on the server

Since Day 12, the shape of the database has been defined by numbered SQL files in the repository,
and Hibernate has run in `validate` mode — it checks the entities against the schema and refuses
to start on a mismatch, but never builds anything.

The consequence is that **a database is not a thing you have, it is a thing you can produce**.
Point the app at an empty Postgres anywhere and eight files construct the whole schema, in order,
with checksums. That property had already been exercised three times — the compose container, the
CI runner, and every developer machine — but always somewhere disposable.

Day 23 was the first time it mattered in production. Flyway connected to an empty Neon database,
found no `flyway_schema_history` table, created one, and applied V1 through V8. The new database
was correct because the old one had never been the source of truth about its own shape.

The counterfactual is worth stating. With `ddl-auto: update` and a schema that had drifted through
hand-run `ALTER TABLE` statements — which is exactly where this project was on Day 8 — the move
would have meant dumping, inspecting, and hoping. Instead it meant changing a hostname.

### Every address was already a variable

Since Day 13, no external address has been hardcoded. Database host, name, user, password; Redis
host and port; Kafka bootstrap servers; the HTTP port; the JWT secret. All of them
`${VAR:sensible-default}`.

The defaults are the interesting part. They point at localhost, so a fresh clone runs with zero
setup. Compose overrides them with service names. Render overrides them with managed hostnames.
Nothing branches on an environment name and there is no `application-prod.yaml`, because a profile
would be a fourth thing to keep in sync and every value it would hold is already a variable.

So "move the database" was not a code change. It was five values in a form.

### The one thing that did need changing, and why it was a variable too

Neon refuses unencrypted connections. The URL template had no SSL parameter, because Render's
managed Postgres sat on a private network where encryption was optional.

The tempting fix is to add `?sslmode=require` and move on. That breaks local development — a
Postgres that doesn't offer TLS rejects a client that demands it. The opposite hardcoding,
`disable`, breaks Neon. Neither value is correct in both places, which is the signal that it
should not be a constant:

```
?sslmode=${DB_SSLMODE:prefer}
```

`prefer` attempts SSL and falls back if unavailable. Local and compose keep working untouched.
Render sets `require`, which removes the fallback and refuses to connect in the clear.

**The default is permissive and the override is strict**, which is the right way round: a
developer who sets nothing gets something that works, and production explicitly asks for the
stronger guarantee rather than inheriting it by luck. A value that is correct by accident looks
identical to one that is correct by design, right up until the accident stops holding.

### What it cost

Two things, both real, both worth naming rather than glossing.

The database is no longer on the same private network as the app. Every query crosses the public
internet under TLS. Correctness is unaffected and the encryption makes it safe, but a private hop
inside one datacentre is faster than a public one between two, and there is now one more provider
in the failure path.

And Neon scales compute to zero after five minutes idle. The first query after a quiet period
pays a wake-up cost — on top of Render's own fifteen-minute spin-down. For a demo that sleeps
most of the day and wants to cost nothing, that trade is obviously right. For anything with real
traffic it would be obviously wrong.

### The general lesson

Portability is not a feature you add when you need it. It is a property that either exists
because of decisions made months earlier, or does not exist at all, and you find out which on the
day you need to move.

The decisions that bought it here — version the schema, parameterise every address, default
permissive and override strict — each looked like ordinary hygiene at the time. None of them was
motivated by "we might change providers." That is usually how this works.


## Why the event id has to be the row's primary key

### The restaurant version

A runner takes a plate out and comes back unsure whether he actually set it down. Sending a second
plate is cheap insurance — but only if the ticket stapled to it carries the same number as the
first. Two plates with two different numbers is not a duplicate, it is a second order, and the
diner gets charged twice. The number has to be written on the ticket in the kitchen, once, before
the plate leaves. A number the runner invents on his way out is a different number every trip.

### The technical version

Delivery is at-least-once by construction. `OutboxPublisher` sends to Kafka and then stamps
`published_at`; if the process dies in the gap, the next sweep finds the row unstamped and sends it
again. Kafka redelivers on consumer failure too. So a merchant will, eventually, see the same event
twice.

That is the correct trade — the alternative is stamping before the send, which loses events instead
of duplicating them. But it hands the merchant a question: is this the same event I already
processed, or a second payment for the same amount?

An id answers it, and only if it is identical on both copies. Which rules out the obvious
implementation:

```java
String payload = "{\"eventId\":\"" + UUID.randomUUID() + "\", ... }";   // wrong
```

Generate the id at publish time and every retry gets a fresh one. The merchant sees two events with
two ids and no way to relate them. That is worse than no id at all, because they will trust it.

The id has to be written once, when the event is created, inside the payment transaction, and never
change again. Which means it already exists: it is `outbox_events.id`. The payload is stored once
and resent verbatim, so every redelivery carries the same id for free — and no new column is
needed. If you find yourself writing a migration for this, you have picked the wrong id.

### Making the two incapable of disagreeing

The trap here is the one the API key hit on Day 12c: generate a credential once into a variable, or
the stored prefix and the stored hash end up belonging to two different keys. The row id and the
payload id can diverge exactly the same way, and every column would still look correctly populated.

So `OutboxEvent`'s three-argument constructor was deleted rather than kept alongside a new one. The
payload is now set after construction, formatted from `event.getId()`. There is no second UUID to
keep in sync because there is nowhere to put one. Two constructors making different guarantees will
eventually be used for the weaker one — the same reasoning that deleted the two-argument
`generateToken` overload on Day 8.

---

## What Redis was doing for free

Idempotency keys used to live in Redis under `SET NX EX`, with a 24-hour TTL. On Day 17 they moved
into Postgres, under a unique constraint, written inside the payment transaction. That move was
right: it made idempotency survive a Redis outage and put it in the same transaction as the thing
it protects.

It also silently dropped the expiry. Postgres has no TTL. Nothing failed, no test went red, and the
table just kept growing — with keys from three weeks ago still being honoured.

That is the shape worth remembering. **A migration between stores moves the data, but not the
guarantees the old store was providing implicitly.** TTL, eviction, ordering, the atomicity of a
multi-key operation — these are properties of the store, not of the data, and they do not travel.
The guarantees you wrote down get re-implemented. The ones the store did for you get lost, and you
notice months later, or not at all.

So `RetentionSweeper` is not new policy. It restores a guarantee that existed and then stopped.

### The two windows are not the same kind of thing

- **Idempotency keys, 24 hours.** A promise to merchants: reuse a key inside the window and you get
  the original payment back. After it, the same key starts a new payment. That is intended, and it
  is the window Stripe publishes.
- **Published outbox rows, 7 days.** Not a promise — a debugging window, "did we actually send that
  event, and when". The outbox is a queue, not an archive; once `published_at` is stamped the row
  has done its job.

Both are constants in code, not configuration, and the distinction generalises. Rate limits and
topic names are configuration because they legitimately differ between environments. How long an
idempotency key is honoured is a product decision, and a promise that changes per environment is
not a promise.

### The clause the whole thing rests on

```sql
WHERE published_at IS NOT NULL AND published_at < :cutoff
```

An old **unpublished** row is not junk. It is precisely a row that has been failing to publish: a
merchant who was never told their payment settled. It is also the oldest row in the table, so the
tempting `WHERE created_at < :cutoff` would eat exactly the events that still matter, oldest first.
The outbox pattern exists to make that loss impossible and one careless DELETE would undo it.

It gets its own test for that reason — a year-old unpublished row has to survive the sweep.

---

## A derived delete is a loop

```java
int deleteByPublishedAtBefore(Instant cutoff);        // looks like one statement
```

It is not. Spring Data implements a derived delete by SELECTing every matching row into the
persistence context and issuing one DELETE per row, so that entity lifecycle callbacks fire. On a
table you are cleaning *because it got big*, that is the worst possible shape: the memory spike is
proportional to the mess you are trying to clear.

```java
@Modifying
@Query("DELETE FROM OutboxEvent e WHERE e.publishedAt IS NOT NULL AND e.publishedAt < :cutoff")
int deletePublishedBefore(@Param("cutoff") Instant cutoff);
```

One statement, nothing materialised. The cost is that it bypasses the persistence context — which
also means it does **not** flush pending changes before running. A test that saved rows with
`save()` and then swept would run the DELETE against a table that does not yet contain them, and
pass for entirely the wrong reason. `saveAndFlush()` in the fixtures is what makes the ordering
real rather than lucky.

### When a partial index is worth it

V7 indexes the outbox partially:

```sql
CREATE INDEX idx_outbox_events_unpublished ON outbox_events (created_at) WHERE published_at IS NULL;
```

The sweeper wants the mirror image of that predicate, and the instinct is to write the mirror-image
partial index. That would be pointless. **A partial index pays off when its predicate selects a
minority of rows.** Unpublished events are a transient backlog, so V7's index stays the size of the
backlog however large the table grows. Published events are nearly the whole table, so a partial
index on them would be no smaller than a plain one and would carry an extra condition the planner
has to match against the query. Plain index, V9.

Being honest about scale: at this project's row counts Postgres will sequential-scan either way.
These exist so the sweep stays cheap as the tables grow, not because anything is slow today.

---

## Validating a string is not validating a destination

`PATCH /api/v1/merchants/me` lets a merchant set the URL their webhooks are delivered to. The DTO
validates the format:

```java
@Pattern(regexp = "^https?://\\S+$")
```

That rejects `ftp://elsewhere.example.com/hook` with a 400. It also accepts
`http://169.254.169.254/latest/meta-data/` with a 200 — a perfectly well-formed URL, and the cloud
instance-metadata endpoint. So is `http://localhost:5432`. So is any address on the private
network.

This is server-side request forgery. What makes a webhook URL different from any other string field
is that **this server** makes the outbound request, with this server's network identity, to a
destination the merchant chose. Signup is `permitAll`, so anyone on the internet can register and
choose one. Even with the response body discarded, the status code and the timing are enough to map
an internal network.

### Why the fix cannot live in validation

The obvious answer is to resolve the hostname at write time and refuse loopback, link-local and
site-local addresses. It does not work, and the reason has a name worth knowing: **DNS rebinding**.
A hostname that resolves to a public address when the URL is saved can resolve to `127.0.0.1` when
the URL is called, because whoever registered it controls the record and its TTL. Nothing about the
string changed. The destination did.

So the check belongs at **delivery** time, in `WebhookConsumer`, against the address actually being
connected to. Format validation at write time is still worth having — it catches typos and
unsupported schemes cheaply — but it is a usability feature, not a security control, and the code
should say so rather than implying otherwise by existing.

### Why it is not closed yet, and when it must be

No broker is deployed on Render, so `WebhookConsumer` never runs and nothing outbound is ever sent.
The hole is real in the code and unreachable in production. That makes it a blocker on deploying
Kafka rather than an incident today — which is the only thing that made it acceptable to ship the
endpoint first and write this section second.

---

## When the tests pass and the thing in front of you disagrees

Forty-one green tests, three commits pushed, and `PATCH /api/v1/merchants/me` returned an empty 403
against the local container. The instinct is to doubt the code. The code was fine.
`docker compose up -d` starts the **existing image**; it does not rebuild when source changes. The
container had come up in 0.4 seconds from an image built before the endpoint existed.

The tell was in the responses, not the logs. The `ftp://` request also returned 403 rather than
400. If the new code were running, validation would have rejected that scheme with a JSON body
naming the field. A 403 means the request never reached the controller at all — and only one thing
stops a request that early.

### Third occurrence of the same pattern

- **Day 14.** Render kept building `c8fa4df`, because the config edits were never pushed.
- **Day 14 again.** `de87094` was pushed, but its diff was one modified line rather than the three
  insertions expected — the edits believed to be in it were not in it.
- **Day 24.** Compose ran a stale image.

Every time, the code was right and the **running artifact was old**. Two days went into the first
two.

The generalisation: `./mvnw test`, a running container, and a deployed service are three different
builds of three different snapshots, and nothing keeps them in step for you. When the tests pass
and the live thing disagrees, suspect the artifact before the logic — `git log origin/main -1` for
what a platform will build, `docker compose up -d --build` for compose. And read the *shape* of the
wrong answer, not just its status: a 403 where a 400 was expected says which layer answered.


## The field initialiser that wasn't

Signup accepted this for twenty-two days:

```json
POST /api/v1/merchants
{"name":"x","email":"e@x.com","password":"hunter2","role":"ADMIN"}
```

and returned an administrator. `/api/v1/merchants/**` is `hasRole("ADMIN")`, so that
account could then read, edit and delete every merchant on the platform. Signup is
`permitAll`, so the attacker needed nothing at all — not a key, not a login, not a
referral.

### Why it worked

Three things lined up, and any two of them would have been harmless.

**One.** `MerchantController.create` took `@RequestBody Merchant` — the entity, which
has a `role` column. Every other write path in the project had a DTO by Day 6.
Signup was written on Day 3, before DTOs existed, and nothing ever went back for it.

**Two.** `Merchant.role` has a field initialiser:

```java
@Enumerated(EnumType.STRING)
@Column(nullable = false)
private MerchantRole role = MerchantRole.MERCHANT;
```

That looks like a safe default and is not one. **A field initialiser runs at
construction. Jackson's setter runs after it.** So by the time the object reached the
service, the "default" had already been overwritten by whatever was in the body.

**Three.** `MerchantService.create` set the id, the API key, the prefix, the hash, the
timestamp and hashed the password — and never touched `role`. It had no reason to:
the field looked like it defaulted correctly.

### The general shape

**A default that is applied before untrusted input is not a default, it is a
suggestion.** This is mass assignment, and it is the same bug that has bitten Rails
(`attr_accessible`), Spring MVC (`@InitBinder` allow-lists) and every framework that
binds request bodies onto persistent objects. The framework is doing exactly what it
was told; the mistake is telling it to bind a body onto a class that has fields the
caller must not control.

### Why the fix is a DTO and not a guard

The tempting fix is one line in the service:

```java
merchant.setRole(MerchantRole.MERCHANT);   // don't
```

That works today and rots immediately. It has to be repeated on every path that
constructs a merchant, forever, and the one that gets forgotten is a vulnerability.
It also leaves `role` visible in the request contract, so a client can reasonably
believe it means something.

`CreateMerchantRequest` has no `role` field. A forged one has nowhere to bind and
evaporates during deserialisation. The attack is not rejected — **it cannot be
expressed.** Same reasoning that removed `merchantId` from `CreatePaymentRequest` on
Day 9 and gave `PATCH /merchants/me` no path variable on Day 24. Three instances of
one idea, and this is the one that was missed.

### The test worth copying

Two tests, and they check different things:

```java
void aRoleInTheSignupBodyIsIgnored()                     // the response SAYS MERCHANT
void aMerchantWhoAskedForAdminStillCannotUseAdminRoutes() // the credential CANNOT act
```

The first would keep passing if someone changed the serialisation while leaving the
authority intact. The second is the one an attacker cares about: sign up asking for
ADMIN, log in, hit `GET /api/v1/merchants`, expect 403. **Assert on what a credential
can do, not on what a response says about it.**

---

## Where an SSRF check has to live

Day 24 shipped `PATCH /api/v1/merchants/me` with the SSRF exposure documented rather
than fixed. Day 25 closed it, and *where* the fix went is the whole lesson.

### What does not work

**Format validation.** `^https?://\S+$` rejects `ftp://` and accepts
`http://169.254.169.254/latest/meta-data/`. That was demonstrated live: two curls,
one 400 and one 200, same endpoint.

**Resolving the hostname when the URL is saved.** This is the fix most people reach
for, and it is defeated by **DNS rebinding**. Whoever registered the hostname
controls its record and its TTL, so a name that resolves to a public address when
you check it can resolve to `127.0.0.1` when you call it. Nothing about the string
changed. The destination did. A check that can be true at write time and false at
call time is not a security control, it is a delay.

### What does

Resolve and check **immediately before connecting**, in `WebhookConsumer`:

```java
if (!targetValidator.isAllowed(url)) {
    log.warn("Refusing to deliver to {} for merchant {} - ...", url, merchantId);
    return;
}
```

`WebhookTargetValidator` rejects loopback, link-local, site-local, the wildcard
address, multicast, and IPv6 unique-local. Two details worth knowing:

**`isSiteLocalAddress()` does not cover `fc00::/7`.** Java's method covers the
*deprecated* `fec0::/10` for IPv6. The range actually used for private IPv6 today
would pass every built-in check, so it needs an explicit test on the first byte.

**Every address a name resolves to must pass.** A hostname with one public A record
and one pointing at `127.0.0.1` is an attack, not a typo, so the loop rejects on any
match rather than accepting on the first good one.

### Fail closed, and fail closed by default

An unresolvable host is **refused**. If you cannot determine where a URL points, you
do not send anything there.

And the escape hatch that makes local development possible defaults to off:

```yaml
allow-private-targets: ${WEBHOOK_ALLOW_PRIVATE_TARGETS:false}
```

A deploy that forgets the variable **blocks** private targets. The opposite default
would mean one missed environment variable silently reopens the hole, and nothing
would fail, and nobody would notice. **Choose the default that is safe when someone
forgets, because someone will forget.**

Contrast this with the rate limiter, which fails *open* on a Redis outage. Both are
right. The question is never "fail open or closed" in the abstract — it is "which
failure is worse here". A rate limiter that fails closed causes the outage it exists
to prevent. An SSRF guard that fails open hands an attacker your internal network.

### How far it actually goes

Honest limit: this is TOCTOU. Java resolves the host for the check, then `RestClient`
resolves again to connect, and in principle the record could change between them.
Closing that properly means pinning the resolved IP and connecting to *it* with an
explicit `Host` header. Worth saying out loud if asked how complete the fix is.

---

## Retry-After, and why a wrong one is worse than none

A 429 tells a client to stop. It does not tell it when it may resume, and without
that a well-behaved client either gives up on a request that would have succeeded or
guesses — usually by retrying immediately, which deepens the overload.

```java
response.setStatus(429);
response.setHeader("Retry-After", String.valueOf(retryAfter));
```

Three decisions in that line.

**Seconds, not an HTTP date.** RFC 9110 allows both. A seconds count is immune to
clock skew between server and client; a date is not.

**Rounded up, never zero.** The window is a fixed minute, so the remaining time is
`60000 - (millis % 60000)`, and that is rounded *up* to whole seconds. Telling a
client to wait 0 seconds when 400ms remain sends it straight back into the same
window and straight back into a 429. **A Retry-After that is too short is worse than
no header at all**, because a client that trusts it retries in a tight loop.

**The calculation lives in `RateLimitService`, not the filter.** The window boundary
is the service's concept. If the algorithm ever becomes a sliding window or a token
bucket, the filter should only have to ask "how long", not know how the answer is
worked out.

And the reason it is written by hand rather than thrown: **filters run before the
DispatcherServlet**, so `@RestControllerAdvice` cannot catch anything from here. That
constraint has now shaped three separate pieces of this codebase.


## Two rules, and why one of them rots

The signup escalation was fixed with a DTO. `PUT /api/v1/merchants/{id}` was the last
route still binding `@RequestBody` to an entity, and it was fixed the same way — even
though it was never exploitable, because the route is ADMIN-only and an administrator
can already change roles.

Fixing an unexploitable route is worth the paragraph, because of *which* rule it buys.

**Rule A.** *The service ignores the fields the caller must not control.*
True of signup before the bug — `MerchantService.create` set the id, key, hash,
timestamp and password. It just never touched `role`. To trust Rule A you have to
read every service method, hold the whole entity's field list in your head, and
re-do that every time anyone edits either file. Nobody does this. Signup stayed
broken for twenty-two days.

**Rule B.** *No controller binds a request body to an entity.*

```bash
grep -rn "@RequestBody" src/main/java/
```

Five hits, five DTOs. That is the entire verification, it takes four seconds, and it
does not depend on anyone remembering anything.

**A rule you can check by reading beats a rule you have to re-verify**, even when the
second one happens to be true today. The exploitable route is why you notice; the
unexploitable one is what makes the rule worth stating. A rule with an untested
exception is not a rule.

### The bug found next door

`update` did this:

```java
Merchant existing = merchantRepository.findById(id).orElse(null);
if (existing == null) {
    return null;
}
```

The controller returned that `null` straight to Jackson, so editing a merchant that
does not exist answered **200 with an empty body**.

That is worse than a 500. A 500 at least tells a client something went wrong; a 200
tells it everything is fine and hands back nothing, and a client that checks the
status code — which is what you want clients to do — proceeds as if the edit landed.

The fix is to call `getById`, which already throws `ResourceNotFoundException`, and
let `GlobalExceptionHandler` turn it into a 404. The shape to watch for is a service
method that returns `null` to signal absence: the null has to be handled by every
caller, and the caller that forgets does not fail loudly.

`delete` had the same shape — it returned `false` for a missing id, so `DELETE`
answered 200 with the body `false`. Both now call `getById` and let it throw, so the
404 is produced once, in `GlobalExceptionHandler`, rather than depending on every
caller remembering to check a return value. No method in the merchant package
signals absence by return value any more, which is the same kind of rule as Rule B
above: checkable by reading, rather than by remembering.

## Counting someone you cannot name

The per-merchant rate limiter cannot protect the login endpoint, and the reason is
structural rather than an oversight: it keys on a merchant id, and a merchant id only
exists once you are authenticated. **The whole point of attacking login is not being
authenticated yet.** So for twenty-five days, `/api/v1/auth/login` had no ceiling and
passwords could be guessed as fast as the network allowed.

The fix is a second counter keyed on the client's address instead:

```java
} else if (LOGIN_PATH.equals(request.getRequestURI())) {
    if (!rateLimitService.isLoginAllowed(clientIp(request))) { reject(response); return; }
}
```

Three things in that are worth more than the code.

### Limit attempts, not successes

The filter runs **before** the controller, so a request with a wrong password is
counted exactly like one with a right password. That is the point. A limiter placed
after authentication, or one that only counted successful logins, would be no
obstacle whatsoever to guessing — the attacker's requests all fail, and failing is
what they are doing.

### Behind a proxy, `getRemoteAddr()` is the proxy

This is the trap, and it is worse than it looks: it does not weaken the limiter, it
turns the limiter into an outage.

Render sits behind Cloudflare. If you count `getRemoteAddr()` there, every request on
the planet arrives from the same handful of edge addresses — so the sixth login
attempt *globally*, in any given minute, locks out every merchant. You have not built
brute-force protection, you have built a denial of service against yourself.

The header to trust is **`CF-Connecting-IP`**, because Cloudflare *overwrites* it.

**`X-Forwarded-For` is the wrong answer**, and it is the one most people reach for.
XFF is *appended* to as a request passes through proxies, so its leftmost entry is
whatever the original caller claimed. An attacker sets a fresh forged value on every
request and the counter never reaches two.

```java
private String clientIp(HttpServletRequest request) {
    String cloudflare = request.getHeader("CF-Connecting-IP");
    if (cloudflare != null && !cloudflare.isBlank()) {
        return cloudflare;
    }
    return request.getRemoteAddr();
}
```

### The trust boundary is part of the design

That method is only correct **behind a proxy that overwrites the header**. Exposed
directly to the internet, anyone could set `CF-Connecting-IP` themselves and the
limit would be worthless.

That is not a flaw to hide, it is a property to write down, and it is written into
the javadoc. Every header-based IP decision in every application has this boundary;
the difference between a good implementation and a bad one is whether somebody stated
where it sits. It is also why the limiter needs verifying against the *deployed*
instance rather than assumed — six wrong logins should produce a 429, and if they do
not, the fallback is in play and the ceiling is global.

### Why it fails open too

Same as its sibling, same reasoning applied to a different question: which failure is
worse? Failing closed means a Redis blip locks every human out of the dashboard.
Failing open means losing brute-force protection for a few minutes — against BCrypt
at cost 10, which is deliberately slow, and only for an attacker who has also managed
to knock over your Redis.

## Caching the API key lookup

The rule that made this safe to add: **cache the lookup, never the decision.** Redis holds
the merchant id, role and key hash under `apikey:<prefix>`; the filter still runs
`ApiKeyHasher.matches` against the presented key every time, so a cache can only ever
save a query, not let a wrong key through.

Staleness is a short list, and the list is the design:

| What changes | Can it make an entry wrong? | Handled by |
|---|---|---|
| Key hash | No - written once at signup | - |
| Role via the API | No - no endpoint changes it | - |
| Role by hand in psql | Yes | TTL (5 min, `APIKEY_CACHE_TTL_SECONDS`) |
| Merchant deleted | Yes | Evicted before and after the delete |

Redis down is a miss, not an error - the filter goes to Postgres as it did before. To
measure the saving: `./mvnw test -Dtest=ApiKeyLookupBenchmark`, which prints p50/p95 for
the lookup alone and for a whole request, cache cold versus warm.

## CORS for the browser demo

**The rule to remember: CORS protects the visitor's browser, not the API.** A browser
refuses to let a page read a response from another origin unless that server says the
page's origin is allowed. curl, Postman and other servers never ask.

| Request from | Without CORS config | With `cors.allowed-origins=https://arv0007.github.io` |
|---|---|---|
| curl / a server | works | works (unchanged) |
| A page on arv0007.github.io | blocked by the browser | allowed - still needs a key |
| A page on any other site | blocked by the browser | blocked by the browser (preflight 403) |

A request carrying `X-API-Key` makes the browser send a **preflight** `OPTIONS` first.
Spring Security's CORS filter answers it before `ApiKeyFilter` or `RateLimitFilter` run,
so preflights never count as login attempts (`CorsIntegrationTest` pins that).

