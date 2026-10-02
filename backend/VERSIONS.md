# Pinned versions

| Component | Version | Note |
|---|---|---|
| Java | 21 | records, sealed interfaces, pattern `switch`, virtual threads |
| Spring Boot | 4.1.1 | `spring-boot-starter-webmvc`, `-jdbc`, `-jackson` |
| Spring Framework | 7.x | via Boot; `JdbcClient`, `TransactionTemplate` |
| Jackson | 3.x | via Boot; package `tools.jackson`, annotations still `com.fasterxml` |
| HikariCP | via Boot | `maximum-pool-size` capped at 20 |
| PostgreSQL JDBC | via Boot | runtime scope |
| Maven | 3.9+ | the Docker build uses `maven:3.9-eclipse-temurin-21` |
| exec-maven-plugin | 3.6.4 | runs the proof harness |
| Postgres | 16-alpine | `ON CONFLICT` needs 9.5+ |
| Next.js (lab) | 16.2.x | unchanged; it cannot tell which backend it talks to |
| Tailwind CSS | 4.1 | no JS config; tokens live in `@theme` |

## Things that will bite you

**Spring MVC on virtual threads, not WebFlux.** `spring.threads.virtual.enabled`
puts every request on a virtual thread. A 500-caller burst parks 480 of them
waiting for a pooled connection without exhausting Tomcat's platform threads,
and the code stays plain blocking JDBC.

**`JdbcClient`, not JPA.** The whole design is one SQL statement:
`INSERT ... ON CONFLICT DO NOTHING RETURNING`. JPA has no way to say that, and
`save()` on an existing id would either merge or throw, neither of which is the
answer you want. Plain SQL through `JdbcClient` says exactly what runs.

**The body is read raw, then validated by hand.** The request hash must cover
the bytes the client sent, so the controller reads the input stream itself.
Validation works on the parsed tree rather than through data binding, because
Jackson would happily coerce `"4200"` or truncate `4200.5` into a valid amount.

**`response_body` is `text`, not `jsonb`.** Postgres normalises jsonb: key
order and whitespace are not preserved. Storing the response as jsonb means a
replay returns different bytes than the original 201, for the same value. The
controller returns the stored string as raw UTF-8 bytes, never re-serialised.

**Spring Boot does not read `.env` files.** `backend/.env.example` lists the
variables, but you have to export them into the shell yourself. Docker Compose
passes them directly.

**The proof uses the JDK `HttpClient` on purpose.** It places no per-host cap
on HTTP/1.1 connections, so 500 callers really open 500 sockets. A client with
a small connection pool would serialise the burst and the naive build would
pass.

**Tailwind v4 has no `tailwind.config.js`.** Tokens are declared with `@theme`
inside the CSS and the PostCSS plugin lives in `@tailwindcss/postcss`.
