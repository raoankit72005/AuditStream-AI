package ai.auditstream;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Configuration
class Access {
    static final BCryptPasswordEncoder HASH = new BCryptPasswordEncoder(12);
    @Bean BCryptPasswordEncoder passwordEncoder() { return HASH; }

    static String encode(String password) {
        Contracts.require(password != null && password.strip().length() >= 12
                && password.getBytes(StandardCharsets.UTF_8).length <= 72,
                "Use at least 12 characters and at most 72 UTF-8 bytes.");
        return HASH.encode(password);
    }

    @Bean
    ApplicationRunner bootstrap(JdbcTemplate db, @Value("${AUDIT_ADMIN_PASSWORD:}") String password) {
        return args -> {
            if (db.queryForObject("SELECT count(*) FROM accounts WHERE role='ADMIN'", Integer.class) == 0) {
                if (password.isBlank())
                    throw new IllegalStateException("Set AUDIT_ADMIN_PASSWORD for the first start.");
                db.update("INSERT INTO accounts(username,password_hash,role) VALUES ('admin',?,'ADMIN') ON CONFLICT DO NOTHING",
                        encode(password));
            }
        };
    }

    static class Account extends User {
        final int revision;
        final String role;
        Account(String username, String password, boolean enabled, String role, int revision) {
            super(username, password, enabled, true, true, true, List.of(new SimpleGrantedAuthority("ROLE_"+role)));
            this.role = role;
            this.revision = revision;
        }
    }

    @Bean
    UserDetailsService users(JdbcTemplate db) {
        return name -> db.query("SELECT * FROM accounts WHERE username=?", (rs,n) ->
                new Account(rs.getString("username"),rs.getString("password_hash"),rs.getBoolean("enabled"),
                        rs.getString("role"),rs.getInt("revision")),name).stream()
                .findFirst().orElseThrow(() -> new UsernameNotFoundException("Invalid credentials"));
    }

    static void log(JdbcTemplate db,String actor,String action,String subject) {
        db.update("INSERT INTO activity(actor,action,subject) VALUES (?,?,?)",actor,action,subject);
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, JdbcTemplate db, StringRedisTemplate redis) throws Exception {
        http.authorizeHttpRequests(a -> a
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET,"/","/index.html","/assets/**","/api/session","/actuator/health").permitAll()
                .requestMatchers("/api/team/**","/api/activity","/api/policies","/api/policies/import").hasRole("ADMIN")
                .requestMatchers("/api/password").authenticated()
                .requestMatchers(HttpMethod.GET,"/api/**").authenticated()
                .requestMatchers(HttpMethod.POST,"/api/**").hasAnyRole("ADMIN","AUDITOR")
                .anyRequest().denyAll())
            .requestCache(c -> c.disable())
            .headers(h -> h.contentSecurityPolicy(c -> c.policyDirectives(
                    "default-src 'self'; img-src 'self' blob:; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")))
            .exceptionHandling(e -> e.authenticationEntryPoint((req,res,ex) -> res.setStatus(401)))
            .formLogin(login -> login.loginProcessingUrl("/api/login")
                .successHandler((req,res,auth) -> {
                    log(db,auth.getName(),"Signed in","Session");
                    res.setStatus(204);
                })
                .failureHandler((req,res,ex) -> res.setStatus(401)))
            .logout(l -> l.logoutUrl("/api/logout").deleteCookies("JSESSIONID")
                .logoutSuccessHandler((req,res,auth) -> {
                    if (auth != null) log(db,auth.getName(),"Signed out","Session");
                    res.setStatus(204);
                }))
            .addFilterBefore(new OncePerRequestFilter() {
                @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res,
                                                         FilterChain chain) throws ServletException, IOException {
                    if (req.getServletPath().equals("/api/login") && "POST".equals(req.getMethod())) {
                        String key = "audit:login:"+req.getRemoteAddr();
                        Long attempts = redis.opsForValue().increment(key);
                        if (attempts == 1) redis.expire(key, Duration.ofMinutes(1));
                        if (attempts > 12) {
                            res.setHeader("Retry-After","60");
                            res.setStatus(429);
                            return;
                        }
                        String password = req.getParameter("password");
                        if (password == null || password.getBytes(StandardCharsets.UTF_8).length > 72) {
                            res.setStatus(401);
                            return;
                        }
                    }
                    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                    if (auth != null && auth.getPrincipal() instanceof Account account) {
                        var session = req.getSession();
                        long now = System.currentTimeMillis();
                        var last = (Long) session.getAttribute("lastInteraction");
                        boolean expired = last != null && now-last >= Duration.ofMinutes(30).toMillis();
                        if (expired || !db.queryForObject("SELECT EXISTS(SELECT 1 FROM accounts WHERE username=? AND enabled AND revision=?)",
                                Boolean.class, account.getUsername(), account.revision)) {
                            SecurityContextHolder.clearContext();
                            session.invalidate();
                            res.setStatus(401);
                            return;
                        }
                        if (last == null || !"true".equals(req.getHeader("X-Audit-Refresh")))
                            session.setAttribute("lastInteraction",now);
                    }
                    chain.doFilter(req,res);
                }
            }, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}

@RestController
@RequestMapping("/api")
class Accounts {
    private final JdbcTemplate db;
    Accounts(JdbcTemplate db) { this.db = db; }

    @GetMapping("/session")
    Map<String,String> session(Authentication auth, CsrfToken token) {
        var result = new HashMap<String,String>();
        result.put("csrf",token.getToken());
        if (auth != null && auth.getPrincipal() instanceof Access.Account user) {
            result.put("username",user.getUsername());
            result.put("role",user.role);
        }
        return result;
    }

    @GetMapping("/team")
    List<Map<String,Object>> list() {
        return db.queryForList("SELECT username,role,enabled,created_at FROM accounts ORDER BY username");
    }

    record NewUser(String username,String password,String role) {}
    @PostMapping("/team")
    @Transactional
    void create(@RequestBody NewUser user, Authentication auth) {
        Contracts.require(user.username()!=null && user.username().matches("[a-z0-9][a-z0-9._-]{2,39}")
                && ("AUDITOR".equals(user.role()) || "VIEWER".equals(user.role())), "Invalid username or role");
        if (db.update("INSERT INTO accounts(username,password_hash,role) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                user.username(),Access.encode(user.password()),user.role()) == 0)
            throw new ResponseStatusException(CONFLICT,"Username already taken");
        Access.log(db,auth.getName(),"Created "+user.role(),user.username());
    }

    record Toggle(boolean enabled) {}
    @PostMapping("/team/{name}")
    @Transactional
    void toggle(@PathVariable String name,@RequestBody Toggle change,Authentication auth) {
        if (db.update("UPDATE accounts SET enabled=?,revision=revision+1 WHERE username=? AND role<>'ADMIN'",
                change.enabled(),name)==0) throw new ResponseStatusException(NOT_FOUND,"Account unavailable");
        Access.log(db,auth.getName(),change.enabled()?"Enabled account":"Disabled account",name);
    }

    record Change(String current,String replacement) {}
    @PostMapping("/password")
    @Transactional
    void password(@RequestBody Change change,Authentication auth,HttpServletRequest request) {
        String hash = db.queryForObject("SELECT password_hash FROM accounts WHERE username=? FOR UPDATE",String.class,auth.getName());
        if (change.current()==null || change.current().getBytes(StandardCharsets.UTF_8).length>72
                || !Access.HASH.matches(change.current(),hash))
            throw new ResponseStatusException(BAD_REQUEST,"Current password is incorrect");
        Contracts.require(!change.current().equals(change.replacement()), "Choose a different password");
        db.update("UPDATE accounts SET password_hash=?,revision=revision+1 WHERE username=?",
                Access.encode(change.replacement()),auth.getName());
        Access.log(db,auth.getName(),"Changed password","Account");
        request.getSession().invalidate();
        SecurityContextHolder.clearContext();
    }

    @GetMapping("/activity")
    List<Map<String,Object>> activity() {
        return db.queryForList("SELECT actor,action,subject,recorded FROM activity ORDER BY id DESC LIMIT 100");
    }
}
