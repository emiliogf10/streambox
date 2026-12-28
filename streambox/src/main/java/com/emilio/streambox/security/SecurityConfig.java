package com.emilio.streambox.security;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.firewall.CompositeRequestRejectedHandler;
import org.springframework.security.web.firewall.ObservationMarkingRequestRejectedHandler;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.body.RequestBodyLimitProperties;
import com.emilio.streambox.security.body.RequestBodySizeLimitFilter;
import com.emilio.streambox.security.ratelimit.RateLimitProperties;
import com.emilio.streambox.security.ratelimit.RateLimitingFilter;
import com.emilio.streambox.security.ratelimit.UserWriteRateLimitingFilter;

import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.DispatcherType;

/**
 * Configuración de seguridad de la aplicación Streambox.
 *
 * <p>
 * Define los componentes utilizados por Spring Security para proteger
 * los endpoints de la aplicación, gestionar el cifrado de contraseñas y
 * procesar la autenticación mediante tokens JWT.
 * </p>
 *
 * <p>
 * Los endpoints relacionados con el registro y la autenticación son
 * accesibles sin autenticación. El resto de endpoints requieren que el
 * usuario esté autenticado.
 * </p>
 */
@Configuration
public class SecurityConfig {

        /**
         * «Cerrar sesión en todos los dispositivos» ({@code POST}, en
         * {@code AuthController}): solo autenticado.
         */
        public static final String LOGOUT_ALL_PATH = "/api/auth/logout-all";

        /**
         * Cambio de contraseña ({@code PUT}, en {@code PasswordController}):
         * solo autenticado.
         */
        public static final String PASSWORD_PATH = "/api/users/me/password";

        /**
         * Configuración pública del CAPTCHA ({@code GET}/{@code HEAD}, en
         * {@code CaptchaController}): pública, porque la necesitan las
         * pantallas de login y registro, donde aún no hay sesión.
         */
        public static final String CAPTCHA_CONFIG_PATH = "/api/auth/captcha";

        /**
         * Crea el componente encargado de cifrar y verificar contraseñas
         * mediante el algoritmo BCrypt.
         *
         * @return {@link PasswordEncoder} configurado con BCrypt
         */
        @Bean
        public PasswordEncoder passwordEncoder() {
                return new BCryptPasswordEncoder();
        }

        /**
         * Reloj de la aplicación. Se declara como bean para poder
         * sustituirlo en las pruebas de los límites de intentos.
         *
         * @return reloj UTC del sistema
         */
        @Bean
        public Clock clock() {
                return Clock.systemUTC();
        }

        /**
         * Crea el filtro que limita por IP los intentos de login y registro, la
         * renovación de sesión, la verificación del correo y el restablecimiento
         * de la contraseña.
         *
         * <p>
         * Recibe el mismo {@link PathPatternRequestMatcher.Builder} que usa
         * {@code requestMatchers(...)} en las reglas de autorización (Spring Boot
         * registra uno; si no existiera, se usa el de por defecto, igual que hace
         * Spring Security). Así el filtro reconoce las rutas exactamente como
         * ellas: decodificadas y sin parámetros de matriz. Comparar el texto de
         * la URI permitía saltarse el límite con {@code /api/auth/%6cogin}.
         * </p>
         *
         * @param properties     límites configurados
         * @param clock          reloj de la aplicación
         * @param errorWriter    escritor de errores JSON de seguridad
         * @param matcherBuilder constructor de matchers de rutas de la aplicación
         * @return filtro de limitación de peticiones
         */
        @Bean
        public RateLimitingFilter rateLimitingFilter(
                        RateLimitProperties properties,
                        Clock clock,
                        SecurityErrorResponseWriter errorWriter,
                        ObjectProvider<PathPatternRequestMatcher.Builder> matcherBuilder) {

                return new RateLimitingFilter(properties, clock, errorWriter,
                                matcherBuilder.getIfAvailable(PathPatternRequestMatcher::withDefaults));
        }

        /**
         * Crea el filtro encargado de procesar los tokens JWT incluidos
         * en las peticiones HTTP.
         *
         * <p>
         * Spring inyecta automáticamente las dependencias necesarias
         * para que el filtro pueda validar los tokens y localizar a los
         * usuarios asociados.
         * </p>
         *
         * @param jwtService     servicio encargado de generar y validar tokens JWT
         * @param userRepository repositorio utilizado para buscar usuarios
         * @param errorWriter    escritor de errores JSON de seguridad (403 CSRF)
         * @param matcherBuilder constructor de matchers de rutas de la aplicación
         * @return instancia configurada de {@link JwtAuthenticationFilter}
         */
        @Bean
        public JwtAuthenticationFilter jwtAuthenticationFilter(
                        JwtService jwtService,
                        UserRepository userRepository,
                        SecurityErrorResponseWriter errorWriter,
                        ObjectProvider<PathPatternRequestMatcher.Builder> matcherBuilder) {

                return new JwtAuthenticationFilter(
                                jwtService,
                                userRepository,
                                errorWriter,
                                matcherBuilder.getIfAvailable(PathPatternRequestMatcher::withDefaults));
        }

        /**
         * Manejador de las peticiones que rechaza el cortafuegos HTTP de Spring
         * Security: 400 {@code MALFORMED_REQUEST} en JSON en lugar del
         * {@code sendError(400)} por defecto, que acababa en un 401 falso desde
         * {@code /error} (ver {@link JsonRequestRejectedHandler}).
         *
         * <p>
         * Spring Security lo encuentra solo: {@code WebSecurity} busca un bean
         * de tipo {@link RequestRejectedHandler} al montar el
         * {@code FilterChainProxy}. Debe haber uno solo; con dos, lo ignoraría
         * en silencio y volvería al de por defecto.
         * </p>
         *
         * <p>
         * Sin un bean propio, Spring compone dos manejadores: uno que marca la
         * observación de la petición (métricas y trazas de Micrometer) como
         * fallida y otro que responde. Aquí solo se sustituye el que responde,
         * para no perder lo primero cuando hay un registro de observaciones
         * activo (Actuator).
         * </p>
         *
         * @param errorWriter         escritor de errores JSON de seguridad
         * @param observationRegistry registro de observaciones, si existe
         * @return manejador de peticiones rechazadas
         */
        @Bean
        public RequestRejectedHandler requestRejectedHandler(
                        SecurityErrorResponseWriter errorWriter,
                        ObjectProvider<ObservationRegistry> observationRegistry) {

                RequestRejectedHandler json = new JsonRequestRejectedHandler(errorWriter);
                ObservationRegistry registry = observationRegistry.getIfAvailable(() -> ObservationRegistry.NOOP);
                if (registry.isNoop()) {
                        return json;
                }
                return new CompositeRequestRejectedHandler(
                                new ObservationMarkingRequestRejectedHandler(registry), json);
        }

        /**
         * Configura la cadena de filtros de seguridad de Spring Security.
         *
         * <p>
         * La configuración establece las siguientes reglas:
         * </p>
         *
         * <ul>
         * <li>Permite el despacho de error ({@link DispatcherType#ERROR}), el
         * reenvío interno a {@code /error} que hace Tomcat tras un
         * {@code sendError} o una excepción no controlada. Ese reenvío no lleva
         * el usuario del token ({@link JwtAuthenticationFilter} no actúa en él),
         * así que con la regla general recibía el 401 del punto de entrada y el
         * cliente veía un 401 falso en lugar del error real (un 500, por
         * ejemplo). La petición original ya pasó la autorización; el reenvío solo
         * describe su error. No abre la ruta: un {@code GET /error} pedido por el
         * cliente es un despacho {@code REQUEST} y sigue cayendo en
         * {@code anyRequest().authenticated()}.</li>
         * <li>Desactiva el CSRF de Spring: la API es stateless y la defensa
         * propia está en {@link JwtAuthenticationFilter} (SameSite=Strict en la
         * cookie y cabecera {@code X-Requested-With: StreamBox} obligatoria en
         * peticiones no seguras autenticadas por cookie; con Bearer no hace
         * falta porque el navegador no lo adjunta solo).</li>
         * <li>Permite el acceso sin autenticación a los endpoints
         * de usuarios y autenticación, a las comprobaciones de salud
         * ({@code /actuator/health}) y a la documentación OpenAPI.</li>
         * <li>La confirmación del correo y su reenvío
         * ({@value RateLimitingFilter#EMAIL_VERIFICATION_PATH} y
         * {@value RateLimitingFilter#EMAIL_VERIFICATION_RESEND_PATH}) son
         * públicas solo con {@code POST} y sin exigir {@code X-Requested-With}
         * (no tienen sesión que proteger, igual que login y registro).</li>
         * <li>«He olvidado mi contraseña»: pedir el enlace
         * ({@value RateLimitingFilter#PASSWORD_RESET_PATH}) y confirmarlo
         * ({@value RateLimitingFilter#PASSWORD_RESET_CONFIRM_PATH}) son
         * públicas solo con {@code POST}, también sin exigir
         * {@code X-Requested-With}. Qué ganaría otra web enviándolas desde el
         * navegador de la víctima (CSRF), aunque pudiera (sin CORS solo puede
         * enviar {@code POST} «simples», {@code text/plain} o formulario, que
         * el controlador rechaza con 415 sin leerlas ni gastar el límite por
         * IP):
         * <ul>
         * <li><b>Pedir el enlace:</b> nada. El email lo elige quien envía la
         * petición, así que el atacante puede hacerlo directamente; el correo
         * solo llega al buzón del titular, y pedir otro no cambia la
         * contraseña ni cierra sesiones.</li>
         * <li><b>Confirmar:</b> nada. Fijar una contraseña elegida por el
         * atacante exige el token, que solo está en el buzón de la víctima (va
         * en el fragmento {@code #token=} del enlace, que el navegador nunca
         * envía a ningún servidor ni en el {@code Referer}). Si el atacante
         * usa un token suyo (de su propia cuenta), solo cambia su propia
         * contraseña: la confirmación no inicia sesión ni toca las cookies de
         * quien la envía, así que tampoco sirve para un «login CSRF».</li>
         * </ul>
         * La cabecera no protegería nada y, en cambio, obligaría a todo cliente
         * a añadirla; además {@link JwtAuthenticationFilter} ignora la cookie
         * de sesión en las dos rutas, para que tener una sesión abierta no
         * provoque un 403.</li>
         * <li>Las vistas de gestión ({@code /api/admin/**}) quedan reservadas a
         * {@code ADMIN} con cualquier método, también la lectura: muestran
         * datos que los usuarios no deben ver (p. ej. series sin
         * episodios).</li>
         * <li>En el catálogo ({@code /api/movies/**}, {@code /api/genres/**} y
         * {@code /api/series/**}, episodios incluidos) la lectura
         * ({@code GET}/{@code HEAD}) es para cualquier usuario autenticado y
         * cualquier otro método queda reservado a {@code ADMIN}, de modo que
         * un endpoint de escritura nuevo nace protegido.</li>
         * <li>{@code /api/users} (el listado de cuentas) es solo para
         * {@code ADMIN} con cualquier método salvo {@code POST} (registro,
         * público). La regla es por ruta y no por método: con
         * {@code HEAD}, que Spring MVC atiende con el {@code @GetMapping},
         * un usuario corriente ejecutaba el listado.</li>
         * <li>{@value #LOGOUT_ALL_PATH} y {@value #PASSWORD_PATH} exigen
         * autenticación con una regla explícita, antes que las demás de sus
         * prefijos.</li>
         * <li>Exige autenticación para cualquier otro endpoint, incluidos los
         * personales de {@code /api/users/me/**} (como los favoritos de
         * series), que usan el id del token y nunca uno de la URL.</li>
         * <li>Registra {@link JwtAuthenticationFilter} antes del filtro
         * estándar {@link UsernamePasswordAuthenticationFilter}.</li>
         * <li>Registra {@link RequestBodySizeLimitFilter} (413 por encima de
         * {@code streambox.http.max-request-body}) justo después de
         * {@link HeaderWriterFilter}: antes que el límite por IP, el filtro JWT
         * (base de datos) y Spring MVC (que es quien lee el cuerpo), y después
         * del que pone las cabeceras de seguridad, para que el 413 también las
         * lleve. Se crea aquí y no como {@code @Bean} para que Spring Boot no
         * lo registre además como filtro de servlet (ver su Javadoc).</li>
         * <li>Registra {@link UserWriteRateLimitingFilter} (escrituras de
         * {@code /api/users/me/**} por usuario, salvo el {@code PUT} de
         * {@value #PASSWORD_PATH}; 429 al pasar de
         * {@code streambox.security.rate-limit.user-writes}) <b>justo después
         * de</b> {@link JwtAuthenticationFilter}: necesita el usuario que deja
         * ese filtro, y así una escritura sin la cabecera CSRF ya se ha
         * rechazado con 403 y no gasta el presupuesto (otra web no puede
         * agotárselo a la víctima). Tampoco es un {@code @Bean}, por lo mismo
         * que el anterior.</li>
         * </ul>
         *
         * @param http                       objeto utilizado para configurar la seguridad
         *                                   HTTP
         * @param jwtAuthenticationFilter    filtro encargado de procesar
         *                                   los tokens JWT
         * @param rateLimitingFilter         filtro que limita los intentos de
         *                                   login y registro por IP
         * @param authenticationEntryPoint   401 en JSON
         * @param accessDeniedHandler        403 en JSON
         * @param requestBodyLimitProperties tamaño máximo del cuerpo de las peticiones
         * @param errorWriter                escritor de errores JSON (el 413 del límite del cuerpo
         *                                   y el 429 de las escrituras por usuario)
         * @param rateLimitProperties        límites configurados (el de escrituras por usuario)
         * @param clock                      reloj de la aplicación
         * @param matcherBuilder             constructor de matchers de rutas de la aplicación
         * @return cadena de filtros de seguridad configurada
         * @throws Exception si se produce un error durante la configuración
         */
        @Bean
        public SecurityFilterChain securityFilterChain(
                        HttpSecurity http,
                        JwtAuthenticationFilter jwtAuthenticationFilter,
                        RateLimitingFilter rateLimitingFilter,
                        JwtAuthenticationEntryPoint authenticationEntryPoint,
                        JwtAccessDeniedHandler accessDeniedHandler,
                        RequestBodyLimitProperties requestBodyLimitProperties,
                        SecurityErrorResponseWriter errorWriter,
                        RateLimitProperties rateLimitProperties,
                        Clock clock,
                        ObjectProvider<PathPatternRequestMatcher.Builder> matcherBuilder) throws Exception {

                http
                                // CSRF de Spring desactivado A PROPÓSITO (CodeQL lo marca como
                                // java/spring-disabled-csrf-protection; alerta revisada y descartada).
                                // Su token CSRF protege sesiones de servidor y esta API es stateless.
                                // La defensa propia, probada en los tests (cap. 9.3 del manual):
                                // cookies SameSite=Strict, cabecera obligatoria X-Requested-With en
                                // toda petición no segura autenticada por cookie (403 CSRF_REJECTED
                                // en JwtAuthenticationFilter), sin CORS (otra web no puede añadir esa
                                // cabecera sin preflight) y solo JSON (nada de formularios).
                                .csrf(csrf -> csrf.disable())

                                // La API es stateless: cada peticion se autentica con el token JWT.
                                // Spring Security no creara ni consultara sesiones HTTP.
                                .sessionManagement(session -> session
                                                .sessionCreationPolicy(SessionCreationPolicy.STATELESS))

                                // Respuestas JSON uniformes en lugar de las paginas HTML por defecto.
                                .exceptionHandling(ex -> ex
                                                .authenticationEntryPoint(authenticationEntryPoint)
                                                .accessDeniedHandler(accessDeniedHandler))

                                .authorizeHttpRequests(auth -> auth
                                                // Despacho de error (reenvio interno a /error tras
                                                // un sendError o una excepcion): permitido para que
                                                // el cliente reciba el codigo real y no un 401 falso.
                                                // Solo coincide con el despacho ERROR que genera el
                                                // propio Tomcat: un GET /error del cliente es REQUEST
                                                // y sigue necesitando token (anyRequest, abajo).
                                                .dispatcherTypeMatchers(DispatcherType.ERROR)
                                                .permitAll()

                                                // Registro, autenticacion y renovacion de sesion son
                                                // publicos. Las rutas salen de RateLimitingFilter para
                                                // que lo publico y lo limitado por IP sean siempre lo
                                                // mismo. El refresh es publico porque se llama
                                                // precisamente cuando el JWT de acceso ha caducado: lo
                                                // autentica la cookie streambox_refresh (en
                                                // RefreshTokenService) y exige la cabecera CSRF (en
                                                // JwtAuthenticationFilter).
                                                .requestMatchers(HttpMethod.POST,
                                                                RateLimitingFilter.REGISTER_PATH,
                                                                RateLimitingFilter.LOGIN_PATH,
                                                                RateLimitingFilter.REFRESH_PATH)
                                                .permitAll()

                                                // Logout: publico e idempotente (revoca la familia del
                                                // refresh token de la cookie, si la hay, y borra las
                                                // dos cookies). Como el refresh, exige la cabecera
                                                // CSRF (en JwtAuthenticationFilter): sin ella otra web
                                                // podria borrar las cookies de la victima.
                                                .requestMatchers(HttpMethod.POST,
                                                                JwtAuthenticationFilter.LOGOUT_PATH)
                                                .permitAll()

                                                // Configuracion publica del CAPTCHA (si esta activado y
                                                // la clave de sitio, que es publica; nunca la secreta):
                                                // la piden el login y el registro, sin sesion. Solo
                                                // lectura (GET y HEAD, que Spring MVC atiende con el
                                                // @GetMapping): cualquier otro metodo cae en
                                                // anyRequest() y pide token. Se declara ANTES de que
                                                // exista el endpoint para que nunca nazca abierto ni
                                                // cerrado por accidente.
                                                .requestMatchers(HttpMethod.GET, CAPTCHA_CONFIG_PATH)
                                                .permitAll()
                                                .requestMatchers(HttpMethod.HEAD, CAPTCHA_CONFIG_PATH)
                                                .permitAll()

                                                // Confirmar el correo y pedir otro enlace: publicos
                                                // (quien los usa aun no puede iniciar sesion) y
                                                // limitados por IP en RateLimitingFilter, de donde
                                                // salen las rutas. Solo POST: cualquier otro metodo
                                                // (GET, HEAD, OPTIONS...) cae en anyRequest() y pide
                                                // token. Sin la cabecera CSRF obligatoria, como login
                                                // y registro: no hay sesion que proteger ni cookies
                                                // que cambiar, el token o el email los pone quien
                                                // envia la peticion (una web ajena no gana nada
                                                // enviandolos en nombre de la victima) y, sin CORS,
                                                // solo puede enviar POST "simples" (text/plain,
                                                // formulario), que el controlador rechaza con 415 y
                                                // que no gastan el limite por IP.
                                                .requestMatchers(HttpMethod.POST,
                                                                RateLimitingFilter.EMAIL_VERIFICATION_PATH,
                                                                RateLimitingFilter.EMAIL_VERIFICATION_RESEND_PATH)
                                                .permitAll()

                                                // "He olvidado mi contraseña": pedir el enlace y
                                                // confirmar con el token y la contraseña nueva.
                                                // Publicos (quien los usa no puede iniciar sesion),
                                                // solo POST y limitados por IP en RateLimitingFilter,
                                                // de donde salen las rutas. Sin la cabecera CSRF
                                                // obligatoria, por lo mismo que la verificacion: ver
                                                // el Javadoc de este metodo.
                                                .requestMatchers(HttpMethod.POST,
                                                                RateLimitingFilter.PASSWORD_RESET_PATH,
                                                                RateLimitingFilter.PASSWORD_RESET_CONFIRM_PATH)
                                                .permitAll()

                                                // Cerrar sesion en todos los dispositivos y cambiar la
                                                // contraseña: solo autenticado (usan el id del token).
                                                // Explicitas aunque anyRequest() ya lo exige: si algun
                                                // dia se abre /api/auth/** o /api/users/**, estas no se
                                                // abren con ellas. Por ruta y no por metodo (cualquier
                                                // otro metodo da 405 a un autenticado, nunca se ejecuta
                                                // sin token).
                                                .requestMatchers(LOGOUT_ALL_PATH, PASSWORD_PATH)
                                                .authenticated()

                                                // Vistas de gestion (p. ej. /api/admin/series, que
                                                // incluye series sin episodios, ocultas a los
                                                // usuarios): cualquier metodo, incluida la lectura,
                                                // es solo para ADMIN. Va antes de las reglas del
                                                // catalogo para que ninguna regla de lectura
                                                // "autenticada" pueda capturarla si algun dia se
                                                // amplia un patron.
                                                .requestMatchers("/api/admin/**")
                                                .hasRole("ADMIN")

                                                // Solo ADMIN puede listar todos los usuarios. La regla
                                                // es POR RUTA (cualquier metodo), no solo para GET:
                                                // HEAD cae en el @GetMapping de Spring MVC, asi que
                                                // con una regla solo de GET un USER ejecutaba el
                                                // listado completo y veia el Content-Length (que
                                                // delata cuantas cuentas hay). El unico metodo publico
                                                // de esta ruta, POST (registro), ya se permitio arriba.
                                                // La coincidencia es exacta: /api/users/me y
                                                // /api/users/me/** no entran aqui y siguen siendo
                                                // "autenticado" (anyRequest).
                                                .requestMatchers(RateLimitingFilter.REGISTER_PATH)
                                                .hasRole("ADMIN")

                                                // Cualquier usuario autenticado puede consultar peliculas.
                                                // HEAD es la misma lectura sin cuerpo (Spring MVC lo
                                                // atiende con los @GetMapping), asi que recibe la
                                                // misma regla que GET.
                                                .requestMatchers(HttpMethod.GET, "/api/movies/**")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.HEAD, "/api/movies/**")
                                                .authenticated()

                                                // Solo ADMIN puede crear, modificar o eliminar peliculas.
                                                .requestMatchers(HttpMethod.POST, "/api/movies/**")
                                                .hasRole("ADMIN")
                                                .requestMatchers(HttpMethod.PUT, "/api/movies/**")
                                                .hasRole("ADMIN")
                                                .requestMatchers(HttpMethod.PATCH, "/api/movies/**")
                                                .hasRole("ADMIN")
                                                .requestMatchers(HttpMethod.DELETE, "/api/movies/**")
                                                .hasRole("ADMIN")

                                                // Cualquier usuario autenticado puede consultar generos.
                                                .requestMatchers(HttpMethod.GET, "/api/genres/**")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.HEAD, "/api/genres/**")
                                                .authenticated()

                                                // Solo ADMIN puede crear, modificar o eliminar generos.
                                                .requestMatchers(HttpMethod.POST, "/api/genres/**")
                                                .hasRole("ADMIN")
                                                .requestMatchers(HttpMethod.PUT, "/api/genres/**")
                                                .hasRole("ADMIN")
                                                .requestMatchers(HttpMethod.PATCH, "/api/genres/**")
                                                .hasRole("ADMIN")
                                                .requestMatchers(HttpMethod.DELETE, "/api/genres/**")
                                                .hasRole("ADMIN")

                                                // Cualquier usuario autenticado puede consultar series
                                                // (listado, busqueda y detalle; el servicio oculta las
                                                // que no tienen episodios).
                                                .requestMatchers(HttpMethod.GET, "/api/series/**")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.HEAD, "/api/series/**")
                                                .authenticated()

                                                // Solo ADMIN puede crear, modificar o eliminar series
                                                // y sus episodios (/api/series/{id}/episodes/**).
                                                .requestMatchers(HttpMethod.POST, "/api/series/**")
                                                .hasRole("ADMIN")
                                                .requestMatchers(HttpMethod.PUT, "/api/series/**")
                                                .hasRole("ADMIN")
                                                .requestMatchers(HttpMethod.PATCH, "/api/series/**")
                                                .hasRole("ADMIN")
                                                .requestMatchers(HttpMethod.DELETE, "/api/series/**")
                                                .hasRole("ADMIN")

                                                // Red de seguridad del catalogo: cualquier otro metodo
                                                // (OPTIONS, TRACE o uno que se use en el futuro) es
                                                // solo para ADMIN. Asi, un endpoint de escritura nuevo
                                                // queda protegido aunque se olvide su regla, en vez de
                                                // caer en anyRequest().authenticated() y quedar abierto
                                                // a cualquier USER. Hoy no hay CORS a proposito
                                                // (manual 9.6, NoCorsIntegrationTest): si algun dia se
                                                // configura, su filtro respondera las preflight antes
                                                // de llegar a la autorizacion.
                                                // Los favoritos de series (/api/users/me/favorites/series)
                                                // no cuelgan de aqui: son personales y caen en
                                                // anyRequest().authenticated().
                                                .requestMatchers("/api/movies/**", "/api/genres/**",
                                                                "/api/series/**")
                                                .hasRole("ADMIN")

                                                // Comprobaciones de salud (Actuator) para balanceadores,
                                                // Docker y Kubernetes: publicas pero sin detalles (solo
                                                // UP/DOWN). El resto de endpoints de Actuator no se
                                                // exponen (ver application.properties).
                                                .requestMatchers(
                                                                "/actuator/health",
                                                                "/actuator/health/**")
                                                .permitAll()

                                                // Documentacion OpenAPI y Swagger UI sin autenticacion.
                                                .requestMatchers(
                                                                "/v3/api-docs/**",
                                                                "/swagger-ui/**",
                                                                "/swagger-ui.html")
                                                .permitAll()

                                                .anyRequest().authenticated())

                                .addFilterBefore(
                                                jwtAuthenticationFilter,
                                                UsernamePasswordAuthenticationFilter.class)

                                // El límite por IP se evalúa antes que nada, incluso
                                // antes de validar el token.
                                .addFilterBefore(
                                                rateLimitingFilter,
                                                JwtAuthenticationFilter.class)

                                // Límite de escrituras personales por usuario: después
                                // del JWT (necesita el usuario y llega cuando ya se ha
                                // rechazado la escritura sin cabecera CSRF).
                                .addFilterAfter(
                                                new UserWriteRateLimitingFilter(
                                                                rateLimitProperties,
                                                                clock,
                                                                errorWriter,
                                                                matcherBuilder.getIfAvailable(
                                                                                PathPatternRequestMatcher::withDefaults)),
                                                JwtAuthenticationFilter.class)

                                // Tope del cuerpo: antes que el límite por IP, el JWT
                                // y Spring MVC; después de las cabeceras de seguridad.
                                .addFilterAfter(
                                                new RequestBodySizeLimitFilter(
                                                                requestBodyLimitProperties,
                                                                errorWriter),
                                                HeaderWriterFilter.class);

                return http.build();
        }
}
