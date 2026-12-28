# Manual del programador — StreamBox

Este manual explica **cómo funciona por dentro** cada parte de StreamBox: qué ocurre cuando arranca la aplicación, qué recorrido hace una petición desde que el navegador la envía hasta que la base de datos responde, y por qué el código está escrito como está.

No sustituye al código ni a su Javadoc: los complementa. El Javadoc explica cada clase por separado; este manual explica **cómo encajan todas**.

> **Cómo leerlo.** Los capítulos 1 a 3 dan la visión general: léelos primero. Los demás se pueden consultar sueltos. Al final hay recetas («cómo añado un endpoint», «cómo añado una columna») y un glosario.
>
> Las rutas de archivo son relativas a la raíz del repositorio. El paquete Java base es `com.emilio.streambox` y está en `streambox/src/main/java/com/emilio/streambox/`; en el texto se abrevia como `…/`.

---

## Índice

1. [Visión general](#1-visión-general)
2. [Recorrido completo de una petición](#2-recorrido-completo-de-una-petición)
3. [Qué pasa al arrancar el backend](#3-qué-pasa-al-arrancar-el-backend)
4. [Configuración, perfiles y variables de entorno](#4-configuración-perfiles-y-variables-de-entorno) (incluye 4.6 Docker y CI)
5. [Base de datos y Flyway](#5-base-de-datos-y-flyway)
6. [Entidades JPA](#6-entidades-jpa)
7. [Repositorios: cómo se generan las consultas](#7-repositorios-cómo-se-generan-las-consultas)
8. [Transacciones, carga diferida y el problema N+1](#8-transacciones-carga-diferida-y-el-problema-n1)
9. [Seguridad (I): la cadena de filtros](#9-seguridad-i-la-cadena-de-filtros)
10. [Seguridad (II): JWT, login y contraseñas](#10-seguridad-ii-jwt-login-y-contraseñas)
11. [Seguridad (III): rate limiting y bloqueo de cuentas](#11-seguridad-iii-rate-limiting-y-bloqueo-de-cuentas)
12. [Seguridad (IV): roles, administrador y «mis» recursos](#12-seguridad-iv-roles-administrador-y-mis-recursos)
13. [Controladores, validación y DTOs](#13-controladores-validación-y-dtos)
14. [Catálogo: paginación, orden y búsqueda](#14-catálogo-paginación-orden-y-búsqueda)
15. [Favoritos («Mi lista»)](#15-favoritos-mi-lista)
    - 15 bis. [Series: temporadas y episodios](#15-bis-series-temporadas-y-episodios)
16. [Gestión de errores](#16-gestión-de-errores)
17. [Actuator, Swagger y logs](#17-actuator-swagger-y-logs)
18. [Frontend: arquitectura](#18-frontend-arquitectura)
19. [Frontend: cliente de API y sesión](#19-frontend-cliente-de-api-y-sesión)
20. [Frontend: pantallas y estado](#20-frontend-pantallas-y-estado)
21. [Frontend: accesibilidad, estilos e imágenes](#21-frontend-accesibilidad-estilos-e-imágenes)
22. [Tests](#22-tests)
23. [Recetas](#23-recetas)
24. [Glosario](#24-glosario)

---

## 1. Visión general

StreamBox es una aplicación tipo Netflix con dos programas independientes que se hablan por HTTP:

| Pieza | Tecnología | Carpeta | Puerto en desarrollo |
| :--- | :--- | :--- | :--- |
| **Backend** (API REST) | Java 21, Spring Boot 4.1, Spring Security, Spring Data JPA (Hibernate), Flyway | `streambox/` | 8080 |
| **Base de datos** | PostgreSQL (H2 en memoria en los tests) | — | 5432 |
| **Frontend** (SPA) | React 19, TypeScript, Vite, Tailwind CSS v4, React Router, TanStack Query | `frontend/` | 5173 |

```
 Navegador ──► Vite (5173) ──/api/*──► Spring Boot (8080) ──JDBC──► PostgreSQL (5432)
   React          proxy                  API REST + JWT               tablas + Flyway
```

El navegador **nunca habla directamente** con el puerto 8080. Vite actúa de proxy: todo lo que empieza por `/api` lo reenvía al backend (`frontend/vite.config.ts`). Así, para el navegador frontend y API están en el mismo origen y no hace falta configurar CORS.

### 1.1 Las capas del backend

El backend sigue una arquitectura en capas. Cada capa solo habla con la de debajo:

```
controller   → recibe HTTP, valida, devuelve DTOs              (…/controller)
   │
service      → lógica de negocio y transacciones                (…/service)
   │
repository   → acceso a datos (Spring Data JPA)                 (…/repository)
   │
entity       → clases que representan tablas (JPA)              (…/entity)
```

Y alrededor, piezas de apoyo:

| Paquete | Para qué sirve |
| :--- | :--- |
| `dto` | Objetos que entran y salen por la API (nunca se exponen las entidades) |
| `mapper` | Convierten entidad ⇄ DTO |
| `specification` | Filtros dinámicos para las búsquedas |
| `security` | Autenticación JWT, autorización, rate limiting, administrador inicial |
| `exception` | Excepciones de dominio y el manejador global de errores |
| `config` | Configuración de OpenAPI (Swagger) |

**¿Por qué tantas capas?** Porque cada una cambia por motivos distintos. Si mañana la API devuelve un campo más, solo cambian el DTO y el mapper; si cambia la base de datos, solo cambian entidad y migración. El controlador no sabe nada de SQL y el repositorio no sabe nada de HTTP.

---

## 2. Recorrido completo de una petición

Sigamos una petición real de principio a fin: el frontend pide la primera página del catálogo, de la película más reciente a la más antigua.

```
GET /api/movies?page=0&size=20&sort=createdAt&direction=desc
Cookie: streambox_token=eyJhbGciOiJIUzI1NiJ9...
```

(El navegador añade la cookie solo; un cliente que no sea el navegador, como Swagger o un script, puede enviar en su lugar `Authorization: Bearer <token>`.)

**1. El navegador.** `useCatalog` (frontend; delega en `usePagedCatalog`, que usa la caché de TanStack Query, ver 19.3) llama a `apiFetch('/movies', { params: {...} })`. `apiFetch` hace el `fetch` con `credentials: 'same-origin'`: el navegador adjunta la cookie `streambox_token` por su cuenta, y JavaScript nunca ve el token.

**2. Vite.** Ve que la ruta empieza por `/api` y la reenvía a `http://localhost:8080`.

**3. Tomcat** (el servidor web que Spring Boot lleva dentro) recibe la petición y la pasa por la **cadena de filtros**.

**4. `RateLimitingFilter`.** Solo actúa en `POST /api/auth/login` y `POST /api/users` (los reconoce con el mismo tipo de comparador de rutas que la autorización; capítulo 11), y en ellas solo cuenta las peticiones que otra web no podría enviar sin *preflight* (capítulo 11, «Qué peticiones gastan el límite»). Esta petición es un `GET`, así que la deja pasar.

**5. `JwtAuthenticationFilter`.** Toma el token de la cookie `streambox_token` (o, si viene, de `Authorization: Bearer`, que tiene preferencia: clientes de API), valida el token (firma, caducidad, emisor), saca el email, busca el usuario en la base de datos y lo deja «apuntado» en el `SecurityContext` como usuario autenticado con su rol. Si el token vino de la cookie y la petición no es segura (POST/PUT/PATCH/DELETE), exige además la cabecera `X-Requested-With: StreamBox` (defensa CSRF): sin ella, 403 `CSRF_REJECTED`.

**6. Autorización.** Spring Security consulta las reglas de `SecurityConfig`: `GET /api/movies/**` exige estar autenticado. Lo está, así que pasa.

**7. `DispatcherServlet`** (el corazón de Spring MVC) busca qué método atiende `GET /api/movies`: es `MovieController.getMovies`. Convierte los parámetros de la URL en `int page`, `int size`, `String sort`, `String direction` y valida `@Min`/`@Max`.

**8. `MovieController.getMovies`** llama a `buildPageable`, que comprueba que `sort` está en la lista blanca, interpreta `direction`, y construye un `PageRequest` ordenado por `createdAt DESC, id DESC`.

**9. `MovieService.getMovies`** abre una **transacción de solo lectura** y llama a `movieRepository.findAll(pageable)`.

**10. Hibernate** genera y ejecuta el SQL. Para una página hacen falta, como mucho, **3 consultas**:

```sql
-- 1) la página
select ... from movies m order by m.created_at desc, m.id desc offset 0 rows fetch first 20 rows only;
-- 2) el total, para saber cuántas páginas hay
select count(m.id) from movies m;
-- 3) los géneros de las 20 películas de golpe (carga por lotes, capítulo 8)
select ... from movie_genres mg join genres g ... where mg.movie_id in (?, ?, ..., ?);
```

**11. El mapeo.** Todavía dentro de la transacción, cada `Movie` se convierte en un `MovieResponse` (`MovieMapper.toResponse`). Es aquí donde se leen los géneros, y por eso tiene que ser dentro de la transacción.

**12. La respuesta.** El controlador envuelve la página en `MoviePageResponse` y Spring la serializa a JSON con Jackson:

```json
{
  "content": [
    { "id": 25, "title": "Dune: Parte Dos", "description": "...", "duration": 166,
      "releaseYear": 2024, "imageUrl": "...", "videoUrl": null,
      "trailerUrl": "https://www.youtube.com/watch?v=...",
      "createdAt": "2026-10-01T18:22:10.123Z",
      "genres": [ { "id": 2, "name": "Aventura" }, { "id": 1, "name": "Ciencia ficción" } ] }
  ],
  "page": 0, "size": 20, "totalElements": 25, "totalPages": 2,
  "hasNext": true, "hasPrevious": false
}
```

**13. De vuelta en el navegador**, `apiFetch` comprueba `res.ok`, interpreta el JSON y se lo da a `usePagedCatalog` (que lo usa `useCatalog`), que lo guarda en la caché de TanStack Query (19.3). La portada se vuelve a pintar, y si el usuario vuelve a ella en el siguiente minuto se pinta desde la caché, sin repetir la petición.

Si algo falla en cualquier punto (token caducado, parámetro inválido, error de base de datos), la petición no sigue: se corta y se devuelve un error JSON con un formato común (capítulo 16).

---

## 3. Qué pasa al arrancar el backend

Cuando ejecutas `.\mvnw.cmd spring-boot:run` desde `streambox/`, ocurre esto, en orden:

1. **`StreamboxApplication.main`** arranca Spring Boot. La clase lleva dos anotaciones importantes:
   - `@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)`: Spring Security, por defecto, crea un usuario `user` con una contraseña aleatoria que imprime en la consola. No lo queremos (los usuarios están en nuestra base de datos), así que se excluye.
   - `@ConfigurationPropertiesScan`: busca los `record` anotados con `@ConfigurationProperties` (`JwtProperties`, `AdminProperties`, `AuthCookieProperties`, `RateLimitProperties`) y los rellena con los valores de los `.properties`.

2. **Se carga la configuración.** Primero `application.properties` (común), luego el del perfil activo (`application-dev.properties` por defecto) y, si existe, `application-local.properties` con tus credenciales (capítulo 4).

3. **Se valida la configuración.** Si `JWT_SECRET` falta, está vacío, es un marcador sin resolver (`${JWT_SECRET}`) o tiene menos de 32 caracteres, **la aplicación no arranca**, y el error explica en español qué falta y cómo generarlo (`openssl rand -base64 48`). Es mejor fallar al arrancar que descubrir el problema al primer login.

   La comprobación está en el constructor del `record` `JwtProperties` y **no** con Bean Validation (`@Size`). Con `@Size`, Spring Boot imprimía el valor rechazado en el log (`Value: "..."`), y ese valor podía ser un secreto real mal copiado; los logs suelen acabar en sistemas con más acceso que el propio secreto. El mensaje nunca incluye el valor ni su longitud. Por la misma razón, `JwtProperties` y `AdminProperties` ocultan los secretos en `toString()`.

4. **Se conecta a la base de datos** y **Flyway** aplica las migraciones pendientes (`V1`, `V2`…). Ver capítulo 5.

5. **Hibernate valida el esquema** (`ddl-auto=validate`): comprueba que cada entidad Java tiene su tabla y sus columnas con los tipos correctos. Si no coinciden, **la aplicación no arranca**. Hibernate no crea ni modifica tablas: eso es cosa de Flyway.

6. **Se crean los beans** (los objetos que gestiona Spring): servicios, repositorios, controladores, filtros… Spring los conecta entre sí por **inyección por constructor**: si `MovieService` necesita un `MovieRepository`, lo pide en su constructor y Spring se lo pasa. Aquí `EmailSenderConfig` elige cómo se envían los correos y, con el perfil `prod` sin servidor SMTP (`SPRING_MAIL_HOST`), **la aplicación no arranca**; en `dev` sin SMTP avisa con un `WARN` de que los correos irán al log (capítulo 10.5). También falla si `streambox.public-url` no es una URL válida o, en `prod`, si falta `STREAMBOX_PUBLIC_URL`.

7. **Se construye la cadena de seguridad** (`SecurityConfig.securityFilterChain`).

8. **`AdminAccountInitializer`** se ejecuta (implementa `ApplicationRunner`, que Spring llama justo después de arrancar). Si `ADMIN_EMAIL` y `ADMIN_PASSWORD` están definidas, crea el administrador si no existe (capítulo 12).

9. **Tomcat empieza a escuchar** en el puerto 8080.

> **Los repositorios no tienen implementación.** `MovieRepository` es una `interface` y nadie escribe una clase que la implemente. Al arrancar, Spring Data genera una implementación en memoria a partir de los nombres de los métodos y las anotaciones (capítulo 7).

---

## 4. Configuración, perfiles y variables de entorno

### 4.1 Los archivos

Todos en `streambox/src/main/resources/`:

| Archivo | Cuándo se usa | Contenido |
| :--- | :--- | :--- |
| `application.properties` | Siempre | Lo común: URL de PostgreSQL, Flyway, JPA, JWT, límites, correo, Actuator |
| `application-dev.properties` | Perfil `dev` (por defecto) | SQL visible en la consola, Swagger activado |
| `application-prod.properties` | Perfil `prod` | Credenciales por variables de entorno, `STREAMBOX_PUBLIC_URL` obligatoria (sin valor por defecto), sin Swagger, sin SQL en logs, logs en JSON. Además, sin SMTP (`SPRING_MAIL_HOST`) no arranca (lo comprueba `EmailSenderConfig`, sección 10.5), y el SMTP exige STARTTLS (sección 4.3) |
| `application-local.properties` | Si existe (está en `.gitignore`) | **Tu** conexión a la base de datos (Supabase o PostgreSQL local). Plantilla: `application-local.properties.example` |
| `src/test/resources/application-test.properties` | Perfil `test` (los tests) | H2 en memoria, secreto JWT fijo, límites muy altos |

`spring.profiles.default=dev` hace que, si no indicas perfil, se use `dev`. Para producción: `SPRING_PROFILES_ACTIVE=prod`.

`spring.config.import=optional:classpath:application-local.properties` es lo que carga tus credenciales. El `optional:` significa que, si el archivo no existe, no pasa nada.

### 4.2 Cómo funcionan los `${...}`

```properties
jwt.secret=${JWT_SECRET}
jwt.access-token-ttl=${JWT_ACCESS_TOKEN_TTL:15m}
```

`${JWT_SECRET}` toma el valor de la variable de entorno `JWT_SECRET`. Lo que va detrás de los dos puntos es el **valor por defecto**: si `JWT_ACCESS_TOKEN_TTL` no existe, vale 15 minutos. (Hasta el 2026-10-08 era `jwt.expiration-hours`/`JWT_EXPIRATION_HOURS`, 24 h; esa variable ya **no se lee**: si la tienes en tu terminal, en un `.env` o en `application-local.properties`, bórrala.)

Además, Spring Boot tiene *relaxed binding*: una variable de entorno `JWT_SECRET` también rellena la propiedad `jwt.secret` aunque no hubiera `${...}`. Las variables de entorno **tienen más prioridad** que los `.properties`. (Esto explica por qué un test que comprueba «sin secreto la app no arranca» fallaba en tu máquina: tenías `JWT_SECRET` definida. Está resuelto en `JwtPropertiesValidationTest`.)

### 4.3 Propiedades que leen nuestras clases

En vez de leer valores sueltos con `@Value`, el proyecto agrupa la configuración en `record`s tipados:

| Prefijo | Clase | Qué controla |
| :--- | :--- | :--- |
| `jwt.*` | `security/JwtProperties` | Secreto (≥32 caracteres) y vida del token de acceso (`access-token-ttl`, 15 min, máximo 1 h) |
| `streambox.auth.refresh.*` | `security/refresh/RefreshTokenProperties` | Vida del *refresh token* (`ttl`, 7 días), tope de la sesión (`family-ttl`, 30 días), gracia entre pestañas (`reuse-grace`, 10 s, máximo 1 min) y limpieza periódica (`cleanup.*`: activada, cada hora, conserva 3 días los rotados) |
| `streambox.admin.*` | `security/AdminProperties` | Email, usuario y contraseña del administrador inicial |
| `streambox.auth.cookie.*` | `security/AuthCookieProperties` | Atributo `Secure` de la cookie de sesión `streambox_token` (por defecto `true`) |
| `streambox.security.rate-limit.*` | `security/ratelimit/RateLimitProperties` | Límites por IP de login, registro, refresh, confirmación del correo (`email-verification.*`, 20 cada 15 min) y reenvío (`email-verification-resend.*`, 5 por hora), «He olvidado mi contraseña» (`password-reset.*`, 5 por hora, y `password-reset-confirm.*`, 20 cada 15 min), y bloqueo de cuentas |
| `streambox.public-url` | `email/PublicUrlProperties` | URL pública de la web con la que se construyen los enlaces de los correos (`<url>/verificar-email#token=…`). Por defecto `http://localhost:5173` (el Vite de desarrollo); en `prod`, obligatoria (`STREAMBOX_PUBLIC_URL`). Absoluta, `http`/`https`, sin usuario, consulta ni fragmento (si no, el arranque falla); la barra final se quita. **Nunca se deduce de la petición**: la cabecera `Host` la escribe el cliente, y un atacante podría hacer que el correo legítimo de su víctima apuntara a su dominio (*host header injection*) |
| `streambox.email.*` | `email/EmailProperties` | Remitente (`from`, `STREAMBOX_EMAIL_FROM`; por defecto `StreamBox <no-reply@streambox.local>`), vida del enlace de verificación (`verification-ttl`, 24 h, entre 5 min y 7 días), vida del enlace de «He olvidado mi contraseña» (`password-reset-ttl`, 1 h, entre 5 min y 24 h: corta a propósito, porque quien tenga el enlace puede fijar la contraseña; sección 10.6), envío en un hilo aparte (`async`, por defecto `true`) y el límite **silencioso** de correos por cuenta (`resend.max-per-window` 3, `resend.window` 1 h, `resend.min-interval` 60 s: pasado el límite se responde el 202 de siempre pero no se envía nada; los enlaces de restablecimiento tienen **su propio cupo** con estos mismos valores) |

**`spring.mail.*`** no es nuestra: son las propiedades estándar de Spring Boot para el SMTP (`spring.mail.host`, `port`, `username`, `password`, `properties.mail.smtp.starttls.enable`...; variables `SPRING_MAIL_HOST`, `SPRING_MAIL_PORT`...). Spring Boot crea el `JavaMailSender` (dependencia `spring-boot-starter-mail`) en cuanto `spring.mail.host` **existe**, aunque esté vacía; por eso `EmailSenderConfig` solo usa SMTP si la propiedad **tiene texto** (`StringUtils.hasText`): un `SPRING_MAIL_HOST=` vacío o en blanco (lo que dejan muchos `.env`) cuenta como «sin SMTP» en todos los perfiles (sección 10.5). Dos ajustes nuestros sobre ellas:

- **Tiempos de espera** (`application.properties`, todos los perfiles): `mail.smtp.connectiontimeout=5000`, `timeout=10000` y `writetimeout=10000` (ms). Jakarta Mail no trae ninguno: con un servidor que acepta la conexión y no contesta, el envío se quedaba colgado para siempre ocupando uno de los 2 hilos del ejecutor de correos; con dos así, no salía ningún correo más. Ahora el envío falla, deja un `WARN` y el hilo queda libre.
- **STARTTLS obligatorio en `prod`** (`application-prod.properties`): `mail.smtp.starttls.enable=true` y `mail.smtp.starttls.required=${STREAMBOX_MAIL_STARTTLS_REQUIRED:true}`. Sin ellos, Jakarta Mail manda en claro el correo (con un enlace de verificación válido 24 h) y, si el servidor pide autenticación, la contraseña SMTP. Con `required`, si el servidor no ofrece STARTTLS el envío falla en lugar de salir sin cifrar. `STREAMBOX_MAIL_STARTTLS_REQUIRED=false` solo para un SMTP de pruebas sin TLS en una red privada: lo hace el `docker-compose.yml` con Mailpit (4.6). Un proveedor con TLS directo en el puerto 465 (sin STARTTLS) necesita además `SPRING_MAIL_PROPERTIES_MAIL_SMTP_SSL_ENABLE=true`.

El indicador de salud del correo que trae ese *starter* está apagado (`management.health.mail.enabled=false`): conectaría con el SMTP en cada `/actuator/health` y, con el SMTP caído, daría `DOWN` a toda la aplicación (y Docker la reiniciaría) por algo que no impide usarla.

Las duraciones se escriben como `1m`, `1h`, `15m` y Spring las convierte en `java.time.Duration` automáticamente.

### 4.4 Variables de entorno

| Variable | Obligatoria | Uso |
| :--- | :--- | :--- |
| `JWT_SECRET` | Sí | Secreto de firma de los tokens (≥32 caracteres). Genera uno: `openssl rand -base64 48` |
| `JWT_ACCESS_TOKEN_TTL` | No (`15m`) | Vida del token de acceso (máximo `1h`). La sesión dura más gracias al *refresh token* (capítulo 10) |
| `ADMIN_EMAIL`, `ADMIN_PASSWORD` | No | Crean el primer administrador. Al crearlo, la contraseña debe cumplir la política del registro (capítulo 10.5); si ya existe, no se valida |
| `ADMIN_USERNAME` | No (`admin`) | Nombre del administrador |
| `STREAMBOX_AUTH_COOKIE_SECURE` | No (`true`) | Atributo `Secure` de la cookie de sesión. Solo debe ser `false` para probar por HTTP plano (el `docker-compose.yml` lo pone a `false` por defecto); detrás de HTTPS, `true` |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | Solo en `prod` | Conexión a la base de datos |
| `STREAMBOX_PUBLIC_URL` | Solo en `prod` (`http://localhost:5173` en `dev`) | URL de la web para los enlaces de los correos (sección 4.3). El `docker-compose.yml` la pone a `http://localhost:<STREAMBOX_PORT>` |
| `SPRING_MAIL_HOST`, `SPRING_MAIL_PORT` | Solo en `prod` | Servidor SMTP. Sin `SPRING_MAIL_HOST`, `prod` no arranca y `dev` escribe los correos en el log. El `docker-compose.yml` apunta a Mailpit (`mailpit:1025`) |
| `SPRING_MAIL_USERNAME`, `SPRING_MAIL_PASSWORD` | No | Credenciales del SMTP, si el proveedor las pide. En `prod` viajan siempre cifradas: STARTTLS es obligatorio (sección 4.3) |
| `STREAMBOX_MAIL_STARTTLS_REQUIRED` | No (`true`, solo en `prod`) | `false` permite enviar sin cifrar si el servidor no ofrece STARTTLS. Solo para un SMTP de pruebas en una red privada: el `docker-compose.yml` lo pone a `false` para Mailpit. Con un SMTP real, no la definas |
| `STREAMBOX_EMAIL_FROM` | No | Remitente de los correos. En producción, una dirección de un dominio que el proveedor SMTP deje usar (si no, acaban en spam o se rechazan) |
| `STREAMBOX_EMAIL_PASSWORD_RESET_TTL` | No (`1h`) | Vida del enlace de «He olvidado mi contraseña» (`streambox.email.password-reset-ttl`, entre `5m` y `24h`; fuera de ese rango el arranque falla). No está como `${...}` en `application.properties`: la rellena el *relaxed binding* (4.2). Si la cambias, cambia también los textos fijos que dicen «1 hora» (la página `/recuperar-contrasena` y la descripción del OpenAPI; el correo la calcula solo) |
| `SPRING_PROFILES_ACTIVE` | No | `prod` en producción |

### 4.5 Base de datos de desarrollo: Supabase (o PostgreSQL local)

Supabase es PostgreSQL gestionado, así que el backend funciona sin cambios de código: solo cambia a qué base de datos se conecta. La conexión se define en **`streambox/src/main/resources/application-local.properties`**, el archivo que Spring importa siempre (`spring.config.import` en `application.properties`) y que git ignora. No hace falta activar ningún perfil.

1. Copia `application-local.properties.example` como `application-local.properties` (misma carpeta).
2. Deja la **opción A** (PostgreSQL local, la URL por defecto es `localhost:5432/streambox`) o sustitúyela por la **opción B** (Supabase) con los valores del botón **Connect** del panel.
3. Arranca como siempre: `.\mvnw.cmd spring-boot:run`.

Funciona porque lo importado desde `application.properties` sobrescribe sus valores por defecto (sección 4.1). Las variables de entorno `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` y `SPRING_DATASOURCE_PASSWORD` ganan a todo (sección 4.2): es lo que usan los tests E2E para apuntar a su propia base y lo que debe usarse para cualquier prueba, porque **arrancar la app sin más se conecta a la base real**.

**Los tests nunca tocan esa base.** Algunos borran tablas enteras al empezar y al terminar, así que se comprobó: con una conexión falsa e inalcanzable en `application-local.properties`, toda la suite con H2 pasa (se comprobó cuando eran 387 tests). Las propiedades de `application-test.properties` ganan a las del archivo local.

Puntos que conviene entender:

- **Pooler.** Usa la cadena *Session pooler* (puerto **5432**). El *Transaction pooler* (puerto 6543) no admite las sentencias preparadas que usa Hibernate. La conexión directa suele ser solo IPv6 y puede no funcionar en tu red.
- **SSL.** `sslmode=require` es obligatorio: Supabase no acepta conexiones sin cifrar.
- **Usuario.** Con el pooler es `postgres.<id-del-proyecto>`, no solo `postgres`.
- **El esquema lo crea Flyway** al arrancar contra la base vacía (aplica `V1` a `V4`), igual que en local.
- **Seguridad: la API pública de Supabase.** Supabase publica automáticamente una API REST sobre el esquema `public`, accesible con una clave pública, y da privilegios por defecto a los roles `anon` y `authenticated`. Como las tablas viven ahí, hay que cerrarla. **Desde la auditoría de octubre de 2026 lo hace la propia aplicación**, en cada arranque: un *callback* de Flyway (`db/callback/postgresql/afterMigrate__close_public_api.sql`, sección 5.4) activa RLS sin políticas en todas las tablas de `public`, retira los privilegios a `anon` y `authenticated` (también sobre secuencias y funciones) y cambia los privilegios por defecto para que lo que se cree después nazca cerrado. La aplicación no se ve afectada porque conecta con el rol `postgres`, propietario de las tablas, que se salta RLS. [`docs/supabase-seguridad.sql`](supabase-seguridad.sql) queda como **respaldo manual** (el mismo bloque, para aplicarlo sin arrancar la app). *Por qué:* antes era un paso manual que solo protegía las tablas que existían el día que se ejecutaba, y las que creaba Flyway después (las de series, por ejemplo) nacían abiertas hasta que alguien se acordaba de repetirlo. **Alcance:** el callback actúa sobre **todas** las tablas y funciones del esquema `public`, no solo las de StreamBox. Si ese mismo proyecto de Supabase aloja otra aplicación que usa la Data API con sus propias políticas RLS, se la rompería; para esa situación se quita la ubicación del callback (`spring.flyway.locations=classpath:db/migration`) y se aplica el cierre a mano solo a las tablas propias. Además, **el primer arranque contra tu Supabase aplica RLS y retira privilegios a `anon`/`authenticated`** (lo mismo que ya hiciste con el script; no toca datos). Lo que sigue sin poder hacer el código: ver cuál es el estado real de tu proyecto Supabase. Lo más robusto es **desactivar la Data API del proyecto** (StreamBox accede por conexión directa), y mirar el log de arranque: un `WARNING` de este callback significa que algo sigue abierto.
- **Mover los datos** de una base a otra: ver `docs/PLAN_DE_ACCION.md` (migración a Supabase). Los `id` se conservan, y por eso hay que comprobar que las secuencias de identidad quedan por encima del mayor `id` (si no, el siguiente `INSERT` chocaría con una fila existente).

### 4.6 Docker y CI

Con Docker, `docker compose up -d --build` levanta la aplicación completa en `http://localhost:8088`. Uso básico en el README; aquí, cómo está montado y por qué.

#### Las imágenes

- **Backend** (`streambox/Dockerfile`), en dos etapas:
  1. **Compilación** con la imagen `maven:3.9-eclipse-temurin-26` (el `pom.xml` compila con `release 21`, así que el bytecode es de Java 21; la etapa de ejecución usa JRE 21). Primero se copia solo `pom.xml` y se descargan las dependencias en una capa propia (`dependency:go-offline`); así, un cambio de código no vuelve a descargarlas. Se compila **sin tests** (`-Dmaven.test.skip=true`), porque los tests van en el CI.
  2. **Ejecución** con un JRE 21 Alpine. El JAR se extrae en capas (`-Djarmode=tools extract`): `lib/`, 65 MB que casi nunca cambian, y `app.jar`, 185 kB. Un cambio de código solo cambia una capa pequeña.

  La aplicación corre con un **usuario sin privilegios** (UID 10001), perfil `prod`, `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError` y un `HEALTHCHECK` contra `/actuator/health/readiness`. Imagen: unos 270 MB.
- **Frontend** (`frontend/Dockerfile`):
  1. Compila con Node 24. Usa `npm ci --ignore-scripts`: los `postinstall` son la vía típica de los ataques a la cadena de suministro y aquí no hacen falta. Después, `npm run build`.
  2. Copia `dist/`, con las portadas, a `nginxinc/nginx-unprivileged`: sin root (UID 101) y en el puerto 8080. La imagen oficial de nginx arranca como root y no funcionaría con `cap_drop: ALL`. Imagen: unos 80 MB.
- **Listas blancas en `.dockerignore`.** Solo entra lo imprescindible (`pom.xml` y `src/main`; las fuentes del frontend). Sobre todo, **`application-local.properties` queda fuera**, porque tiene las credenciales de Supabase. Si entrara en la imagen, el contenedor llevaría tus credenciales y se conectaría a tu base de desarrollo. Se comprobó listando el JAR y el sistema de archivos de la imagen. Por la misma razón, `pom.xml` lo excluye también del JAR que genera un `mvnw package` en local (`maven-jar-plugin`), aunque sigue en `target/classes` para `spring-boot:run`, el IDE y los tests.

#### `docker-compose.yml`

- **Servicios:**
  - `db`: `postgres:16.15-trixie`, la misma versión mayor que los tests con Testcontainers. Datos en el volumen `streambox_db-data`, que `docker compose down -v` borra.
  - `mailpit`: `axllent/mailpit:v1.31.6`, un **SMTP de pruebas con bandeja web**: recibe los correos del backend (el enlace para confirmar el email al registrarse) y no los entrega a nadie; se leen en **`http://localhost:8025`** (`MAILPIT_PORT`). Hace falta porque el perfil `prod`, el del compose, no arranca sin SMTP (sección 10.5). Guarda como mucho 500 correos en `/tmp` (en memoria): se pierden al pararlo. En un despliegue real no va: el backend usa el SMTP de un proveedor (`SPRING_MAIL_*`), un remitente del dominio (`STREAMBOX_EMAIL_FROM`) y la URL pública real (`STREAMBOX_PUBLIC_URL`); y con las redes de este compose el backend no tiene salida a Internet, así que también habría que cambiarlas.
  - `backend`: espera a que `db` y `mailpit` estén sanos (sin Mailpit arrancaría igual, pero el correo de quien se registrase en ese momento se perdería). El compose le pone `SPRING_MAIL_HOST=mailpit`, `SPRING_MAIL_PORT=1025`, `STREAMBOX_MAIL_STARTTLS_REQUIRED=false` (el perfil `prod` exige STARTTLS y Mailpit no tiene TLS; el correo no sale de la red interna `mail-network`; con un SMTP real hay que quitarla), `STREAMBOX_PUBLIC_URL=http://localhost:<STREAMBOX_PORT>` (cámbiala en el `.env` si abres la web con otra dirección) y `STREAMBOX_EMAIL_FROM`.
  - `frontend`: nginx; espera a que el backend esté sano.
- **Redes** (mínimo privilegio):
  - `db-network` (interna): solo `db` y `backend`.
  - `app-network` (interna): `backend` y nginx. Al ser interna, **el backend no tiene salida a Internet**, que no necesita.
  - `mail-network` (interna): solo `backend` y `mailpit` (SMTP en el 1025, que no se publica).
  - `edge`: solo nginx, no interna, porque Docker solo publica puertos en ese tipo de red.
  - `mail-ui`: solo `mailpit`, no interna por el mismo motivo (publicar su web). Separada de `edge` para que nginx y Mailpit no se vean.
- **Puertos.** El de la aplicación es el de nginx: `STREAMBOX_PORT` (8088 por defecto), solo en `127.0.0.1` salvo que cambies `STREAMBOX_BIND_ADDRESS`. El otro es la web de Mailpit (`MAILPIT_PORT`, 8025), **siempre** en `127.0.0.1` y sin variable para abrirla a la red: no tiene contraseña y enseña enlaces de verificación válidos. No se usan el 8080 ni el 5173, así que no chocan con tu entorno de desarrollo. Para depurar la base, un `docker-compose.override.yml` (ignorado por git) puede publicarla en `127.0.0.1:15432`; hay un ejemplo comentado en el compose.
- **Endurecimiento** de los cuatro servicios: sin root (`db` con `user: postgres`; `mailpit`, cuya imagen arranca como root sin necesitarlo, con `user: "65534:65534"`, *nobody*), `read_only` con `tmpfs` donde hace falta escribir, `cap_drop: ALL`, `no-new-privileges` y límite de memoria. Mailpit lleva además `MP_DISABLE_VERSION_CHECK=true` (no pregunta a GitHub por versiones nuevas) y `MP_ALLOWED_HOSTS=localhost,127.0.0.1`, contra el *DNS rebinding*: publicar la web en `127.0.0.1` no basta, porque una página maliciosa puede hacer que su propio dominio resuelva a `127.0.0.1` y leer desde tu navegador la API de Mailpit, que no tiene contraseña y guarda enlaces de verificación válidos. Esa petición llega con el dominio del atacante en la cabecera `Host` y Mailpit la rechaza con 403 (compara el nombre sin el puerto; las IP de *loopback* siempre valen, así que la API de la prueba de humo del CI sigue funcionando).
- **Variables.** Salen de `.env` (ignorado por git; plantilla `.env.example`). Las obligatorias, `POSTGRES_PASSWORD` y `JWT_SECRET`, van **vacías a propósito** en la plantilla: si se copia sin rellenar, compose se niega a arrancar (`${VAR:?mensaje}`) en lugar de arrancar con un secreto público. `DB_URL`, `DB_USERNAME` y `DB_PASSWORD` se construyen a partir de `POSTGRES_*`, y `STREAMBOX_PUBLIC_URL` a partir de `STREAMBOX_PORT` (interpolación anidada, `${STREAMBOX_PUBLIC_URL:-http://localhost:${STREAMBOX_PORT:-8088}}`). Opcionales del correo: `MAILPIT_PORT`, `STREAMBOX_PUBLIC_URL`, `STREAMBOX_EMAIL_FROM`. **Las variables de la terminal ganan al `.env`.** Los secretos se ven en `docker inspect`; la mejora sería usar *Docker secrets*.
- **Registrarse con Docker:** regístrate en `http://localhost:8088/registro`, abre `http://localhost:8025`, abre el correo «Confirma tu correo en StreamBox» y su enlace (`http://localhost:8088/verificar-email#token=…`), pulsa «Confirmar mi correo» e inicia sesión. El administrador de `ADMIN_EMAIL` nace confirmado.

#### nginx (`frontend/nginx/default.conf`)

Es la única puerta de entrada a la aplicación (Mailpit publica aparte su bandeja de pruebas).

- **SPA:** fallback a `index.html`, para que recargar `/series/7` funcione.
- **Proxy de `/api/`** a `backend:8080`. Es el mismo origen, así que no hace falta CORS, igual que con el proxy de Vite en desarrollo. Usa `resolve`, para seguir funcionando si el backend se reinicia y cambia de IP, y `proxy_connect_timeout 5s`, para que un backend caído dé error enseguida y no a los 60 s.
- **`X-Forwarded-For` se fija con la IP real** (`$remote_addr`). El backend, en el perfil `prod` con `forward-headers-strategy=native`, limita los logins por esa IP. Si se usara `$proxy_add_x_forwarded_for`, un atacante podría inventarse una IP en cada petición. Se comprobó:
  - directo al backend, con una IP falsa distinta en cada petición, 13 de 13 intentos se saltan el límite;
  - a través de nginx, el 10.º intento ya da 429.
- **Caché:** `index.html` (y con él todas las rutas de la SPA) con `no-store`: el navegador no guarda copia del documento, así que tras cerrar sesión el botón Atrás no puede enseñar desde la caché una pantalla ya cargada con datos de la cuenta, y tras un despliegue nadie se queda con la versión vieja. `/assets/` (nombres con hash) un año e `immutable`; `/covers/` un día. Va en un `map` a nivel de `server` y no en un `add_header` del `location`, que anularía las cabeceras de seguridad (comprobado con `curl -I`: `/`, `/series/7` e `/index.html` llevan `no-store` y todas las cabeceras de seguridad). Un recurso que no existe da 404, no `index.html`.
- **Tamaño del cuerpo:** `client_max_body_size 64k` a nivel de `server` (una directiva, no un `add_header`: no rompe la herencia de las cabeceras de seguridad), el mismo límite que el backend (cap. 13.3). En `/api/`, `error_page 413 @api_payload_too_large` devuelve el 413 en JSON (`PAYLOAD_TOO_LARGE`) como lo haría el backend, para que el frontend lo trate igual; la `location` con nombre no tiene `add_header` propio, así que hereda todas las cabeceras. Antes regía el 1 MB por defecto de nginx.
- **No se publica:** `/actuator` no es accesible desde fuera, y las rutas con `;` dan 400. El `;` es un truco clásico para saltarse reglas de seguridad por ruta en Java.
- **Cabeceras de seguridad**, en todas las respuestas (`always`), declaradas una sola vez en el `server`. Si un `location` tuviera su propio `add_header`, dejaría de heredarlas.
  - Una **CSP** estricta: `default-src 'self'; script-src 'self' https://challenges.cloudflare.com; style-src 'self'; img-src 'self' https:; media-src 'self' https:; connect-src 'self'; frame-src https://www.youtube-nocookie.com https://challenges.cloudflare.com; object-src 'none'; base-uri 'self'; form-action 'self'; frame-ancestors 'none'`. Es la segunda línea de defensa contra XSS: aunque se colara HTML, el navegador no ejecutaría scripts en línea, y `connect-src 'self'` impide que un script colado envíe datos a otro servidor. (El token ya no es accesible para JavaScript: va en una cookie HttpOnly.)
  - **`https://challenges.cloudflare.com`** en `script-src` y `frame-src` es el CAPTCHA (11.4): el script del widget y su `<iframe>`, sin comodines.
  - **`frame-src https://www.youtube-nocookie.com`** es la otra apertura: deja cargar el `<iframe>` del modal «Ver tráiler» (`/embed/<id>` en el dominio «sin cookies» de YouTube) y nada más, ni `youtube.com` ni comodines. Sin ella, los iframes caen en `default-src 'self'` y el reproductor queda bloqueado. No se añade `child-src`: los navegadores actuales miran `frame-src` primero, uno antiguo que no la entendiera bloquearía el tráiler (falla cerrado) y `child-src` rige además los *workers*, así que abriría más de lo necesario. Lo que el reproductor cargue dentro de su iframe lo controla la CSP de YouTube, no la nuestra.
  - `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: strict-origin-when-cross-origin`, una `Permissions-Policy` restrictiva y `Cross-Origin-Opener/Resource-Policy: same-origin`.
  - **`Permissions-Policy` y el reproductor:** deniega a todos (`()`) la cámara, el micrófono, la ubicación, los pagos, etc. Las cuatro funciones que usa el reproductor (`autoplay`, `fullscreen`, `encrypted-media` y `picture-in-picture`) se permiten **solo** a `self` y a `"https://www.youtube-nocookie.com"`. Hace falta `self` porque una página solo puede delegar en un iframe lo que ella misma tiene permitido. Antes, `autoplay=()` impedía que el tráiler arrancara solo, y las otras tres no aparecían, así que valían los valores por defecto del navegador (`picture-in-picture` para cualquier iframe). Ahora están limitadas a YouTube. El iframe tiene que pedirlas además en su atributo `allow`. `accelerometer` y `gyroscope` (vídeos de 360°) siguen denegados también para YouTube.
  
  Se comprobó recorriendo toda la app en Chromium: **0 violaciones**, y un script en línea de control quedó bloqueado. La CSP no se aplica en `npm run dev`, porque Vite inyecta código en línea. HSTS está comentado porque por HTTP los navegadores lo ignoran; se activará cuando haya HTTPS.

#### CI (`.github/workflows/ci.yml`)

Se ejecuta en cada `push` a `main`, en cada pull request y a mano. Lanza cuatro jobs en paralelo en `ubuntu-latest`:

| Job | Qué hace |
| :--- | :--- |
| `backend` | `./mvnw -B -ntp verify` con Temurin 21. Los runners traen Docker, así que **los tests de PostgreSQL se ejecutan siempre**. Si falla, sube los informes de surefire |
| `frontend` | `npm ci --ignore-scripts`, `build`, `lint` y `test` con Node 24 |
| `e2e` | Playwright con su propio backend H2 (8099) y Vite (5199), y caché de los navegadores. Si falla, sube el informe |
| `docker` | Construye las dos imágenes (caché `type=gha`, sin publicarlas en ningún registro), levanta el stack con un `.env` de secretos aleatorios (`openssl rand`, enmascarados en el log) y comprueba con `curl` la CSP (que su `frame-src` admita solo `https://www.youtube-nocookie.com`), el 401 de la API, el login del administrador (204 con la cookie `streambox_token` HttpOnly, y `GET /api/users/me` con esa cookie devuelve rol `ADMIN`), el refresh y **el registro con verificación del correo de punta a punta**: alta (202, con un nombre y un email con sufijo aleatorio para poder repetir la prueba sobre la misma base), login antes de confirmar (401 `INVALID_CREDENTIALS` con `remainingAttempts`, la misma respuesta que una contraseña incorrecta: capítulo 10.4, punto 6; gasta un intento, que el login correcto del final pone a cero), el correo llega a Mailpit por SMTP (lo lee con su API, `GET http://127.0.0.1:8025/api/v1/message/latest?query=to:"<email>"`, reintentando hasta 30 s porque el envío es asíncrono), su enlace apunta a `http://localhost:<STREAMBOX_PORT>`, el token confirma la cuenta (204) y el login funciona (204); y, con esa misma cuenta, **«He olvidado mi contraseña»** (10.6): la petición da 202, el correo con `/restablecer-contrasena#token=` llega a Mailpit (se espera a que el último correo de esa dirección sea el de restablecimiento) con el enlace a `http://localhost:<STREAMBOX_PORT>`, la confirmación con una contraseña nueva da 204 (el CHECK de la `V10` admite `PASSWORD_RESET` en PostgreSQL), el login con la nueva 204 y con la vieja 401. El `.env` de la prueba no necesita nada del correo: el compose fija el SMTP y la URL pública. Siempre termina con `down -v` |

Ningún job usa secretos del repositorio y el token solo tiene `contents: read`. Las *actions* van fijadas **por SHA** y no por etiqueta, porque una etiqueta se puede mover a código malicioso (ocurrió con `tj-actions` en 2025); Dependabot actualiza el SHA y su comentario. La sintaxis se validó con `actionlint`.

#### Escaneo de seguridad (`.github/workflows/seguridad.yml`)

**El problema.** Dependabot propone versiones nuevas, pero nada avisaba de que una dependencia que ya usamos (directa o transitiva) tiene una vulnerabilidad conocida, ni paraba un pull request que la introdujera. Y una vulnerabilidad nueva se publica **sin que cambie nuestro código**: un CI que solo corre al hacer push no se entera.

**Cuándo corre:** en cada `push` a `main`, en cada pull request, a mano (Actions → Seguridad → *Run workflow*) y **cada lunes a las 04:17 UTC** aunque nadie toque nada, antes de los pull requests de Dependabot (07:00). Va en un workflow aparte de `ci.yml` por esa ejecución semanal y para que «el código funciona» y «las dependencias son seguras» salgan como resultados separados.

| Job | Qué escanea | ¿Rompe el CI? |
| :--- | :--- | :--- |
| `npm-audit` | `frontend/package-lock.json` contra la base de avisos de GitHub (la de `npm audit`). No instala nada: `--package-lock-only` lee el árbol del lockfile, que ya marca qué es de desarrollo | **Sí**, con una vulnerabilidad **alta o crítica en producción** (`--omit=dev --audit-level=high`) o **crítica en cualquiera** (`--audit-level=critical`) |
| `osv` | OSV-Scanner (Google, base `osv.dev`, sin claves) sobre `streambox/pom.xml` **con las transitivas** y `frontend/package-lock.json` (incluidas las de desarrollo) | **Sí**, con **cualquier** vulnerabilidad sin excepción vigente en `osv-scanner.toml`, si el escaneo **no termina** (registro caído, manifiesto que no se resuelve) y si `osv-scanner.toml` incumple las reglas de las excepciones |
| `codeql` | Análisis estático del código: Java (`java-kotlin`), TypeScript (`javascript-typescript`) y los propios workflows (`actions`: inyección de `${{ }}` en `run:`, permisos excesivos...) | **No** por sí solo (ver abajo) |

- **¿Por qué dos umbrales en npm?** Las dependencias de producción (React, TanStack Query...) acaban en el navegador del usuario; las de desarrollo (Vite, Vitest, Playwright) solo corren en tu equipo y en el CI. OSV-Scanner sigue viéndolas todas, y es más estricto: falla con cualquiera.
- **Las transitivas de Maven.** El `pom.xml` solo declara las directas (18 paquetes) y las versiones las pone el padre `spring-boot-starter-parent`. OSV-Scanner v2 resuelve el árbol completo él solo descargando los pom de Maven Central, sin ejecutar Maven: en local vio **176 paquetes de Maven** (las 18 directas y 158 transitivas), con las versiones de Tomcat y Jackson que gestiona Spring Boot, y también respeta las propiedades que las sobrescriben en nuestro `pom.xml` (ver más abajo: resuelve las mismas versiones que `mvnw dependency:list`). No hace falta generar antes un `dependency:tree`.
- **Por qué un job propio y no el workflow reutilizable oficial de OSV** (`google/osv-scanner-action`): el reutilizable **falla abierto**. Con Maven Central u osv.dev inalcanzables, el escáner sale con error (código 127, `failed resolution for streambox/pom.xml`) pero deja un `results.json` con `"results": []`; el reutilizable solo comprueba que el archivo exista, su informe dice «No issues found» y el job sale **en verde sin haber analizado nada**. Peor aún, en `main` ese informe vacío **cerraría las alertas** abiertas en la pestaña Security. Por eso el job `osv` llama a `.github/scripts/osv-escanear.sh`, que **falla cerrado**:
  1. Ejecuta el escáner de la imagen oficial con `docker run` (código en solo lectura, resultados en el directorio temporal del runner). Llama al binario directamente porque el punto de entrada de la imagen convierte el 128 («no encontré ningún manifiesto») en 0.
  2. Falla si el código de salida no es 0 (sin vulnerabilidades) ni 1 (hay vulnerabilidades), si el log contiene `Error during extraction` o `failed resolution` (un manifiesto roto puede convivir con un 1 por las vulnerabilidades de otro) o si no hay `results.json`. Y además comprueba **en positivo** que se analizó lo que tenía que analizarse, porque la lista negra de textos sola no basta (si una versión futura cambia esos mensajes, o un manifiesto deja de detectarse, saldría 0 sin haber mirado Maven y, en `main`, se cerrarían las alertas): con `--all-packages`, `results.json` lista **todos** los paquetes analizados (sin la opción, un escaneo limpio y uno vacío dan el mismo `"results": []`; el SARIF no cambia), y el script exige que `streambox/pom.xml` tenga al menos **100** (hoy 176: 18 directas + 158 transitivas; si la resolución de transitivas fallara en silencio saldrían 18) y `frontend/package-lock.json` al menos **150** (hoy 222). Se cuenta en el JSON y no en la línea `Scanned … found N packages` del log porque esa línea solo cuenta las 18 directas del `pom.xml` (comprobado: con `--no-resolve` el log es idéntico al de un escaneo bueno) y porque el log se puede falsear con texto del repositorio. **La lista de manifiestos exigidos (`MANIFIESTOS_EXIGIDOS`, al principio del script) se mantiene a mano:** un manifiesto nuevo se escanea igualmente, pero no se exige hasta añadirlo; si uno de los dos se mueve o se borra, el job falla hasta actualizar la ruta.
  3. Solo entonces genera el SARIF con `osv-reporter` (misma imagen; `--fail-on-vuln=true` hace que salga con 1 si hay vulnerabilidades y pinta la tabla en el log) y publica la salida `sarif` del paso.
  4. El paso de subida (`github/codeql-action/upload-sarif`, categoría fija `osv-scanner`) solo corre si existe esa salida: se sube con vulnerabilidades (es cuando interesa verlas), **nunca** tras un escaneo incompleto.
  5. La salida de `osv-scanner` y `osv-reporter` va entre `::stop-commands::<token>` y `::<token>::` (token aleatorio de `openssl rand`): el runner trata como comando cualquier línea que empiece por `::`, y el log de OSV repite texto del repositorio, que controla quien abre un pull request. Comprobado con v2.6.0: escapa los saltos de línea de los nombres de archivo (`%0A`), pero un `groupId` con `&#10;::set-output name=sarif::/ruta` en un `pom.xml` sale tal cual en el error de resolución; sin el bloque, eso inyectaba anotaciones `::error::` falsas y podía dar valor a la salida `sarif` de un escaneo fallido. Los `::error::`/`::group::` del propio script van fuera del bloque.
- **La versión de OSV-Scanner se sube a mano.** La imagen va fijada por **digest** en la variable `OSV_IMAGEN` del job (`ghcr.io/google/osv-scanner-action:v2.6.0@sha256:…`): una etiqueta se puede mover a otra imagen, el digest no. Pero **Dependabot no actualiza un digest escrito en un `run:` o en una variable** (solo los de `uses:`, Dockerfiles y compose). Cuando salga una versión nueva de `google/osv-scanner-action`, cambia la etiqueta y su digest juntos; el digest lo da `docker buildx imagetools inspect ghcr.io/google/osv-scanner-action:vX.Y.Z` (la línea `Digest:` de arriba, la de la lista de manifiestos, que vale para cualquier arquitectura), y prueba el script en local (ver abajo) antes de subirlo. **Con la versión nueva, vuelve a comprobar que el script sigue fallando cerrado**: que con Maven Central bloqueado salen los mismos textos de la lista negra (`Error during extraction`, `failed resolution`) y que `results.json` mantiene el formato que usa la comprobación en positivo (`results[].source.path` con la ruta bajo `/src` y `results[].packages`, con las transitivas de Maven incluidas). El comentario junto a `OSV_IMAGEN` lo recuerda.
- **Permisos:** global `contents: read`; `security-events: write` solo en `osv` y `codeql`, que publican en la pestaña Security. Ningún job usa secretos. Como el repositorio es público, la subida no necesita `actions: read`; si pasara a privado, habría que añadirlo a esos dos jobs (github/codeql-action#2117). Cada permiso lleva su porqué en un comentario en la misma línea (lo pide `zizmor`, el analizador de seguridad de workflows).

**Cómo se añade una excepción (OSV).** Lo normal es arreglar: subir la versión, o fijar la transitiva (en Maven, sobrescribiendo la propiedad de versión del padre, p. ej. `<tomcat.version>`; en npm, con `overrides`). Solo si no hay arreglo o el aviso no nos afecta, se añade en `osv-scanner.toml` (raíz del repositorio) un bloque por aviso:

```toml
[[IgnoredVulns]]
id = "GHSA-xxxx-xxxx-xxxx"       # el de la columna «OSV URL» del informe
ignoreUntil = 2026-12-31          # caducidad: después, el CI vuelve a fallar
reason = "Qué parte no nos afecta y por qué, o qué versión estamos esperando."
```

Nunca un paquete entero ni todo de golpe: cada excepción es un aviso concreto, con motivo y caducidad (corta: semanas mejor que meses), para que se revise en lugar de olvidarse. Si una excepción sobra, OSV lo dice en el log (`has unused ignores`).

**Excepción vigente (hasta el 2027-02-26):** `GHSA-j78m-9g88-c867` (CVE-2026-142242), `jjwt-impl` 0.13.0, sin versión arreglada. El aviso: jjwt descomprime sin límite un token cifrado (JWE), así que uno de pocos KB puede agotar la memoria. **No es explotable aquí:** jjwt solo descomprime después de verificar la firma o de descifrar, y el parser de `JwtService` solo conoce la clave de firma HS256; cualquier JWE, y cualquier JWT sin firma válida, se rechaza antes. Lo comprueban con «bombas» reales (32 MiB en unos 44 KB) `JwtCompressionBombTest` y `JwtCompressionBombIntegrationTest`, que miden la memoria reservada y llevan un control que sí las descomprime. Si alguien añade `decryptWith` o `keyLocator` a ese parser, la excepción deja de valer. Cuando salga un jjwt arreglado: actualizar y borrar la excepción; los tests se quedan.

**Estas reglas las hace cumplir el CI**, no solo el comentario del `.toml`: OSV acepta sin quejarse un `[[IgnoredVulns]]` sin `reason` ni `ignoreUntil` (ignora el aviso **para siempre**), un `ignoreUntil` entre comillas (es una cadena, no una fecha) y `[[PackageOverrides]]` con `ignore = true` (ignora un paquete **entero**, también las vulnerabilidades que se publiquen mañana). Por eso el primer paso del job `osv` ejecuta `.github/scripts/validar_osv_toml.py` (Python estándar con `tomllib`), que falla si alguna excepción no tiene `id`, tiene un `reason` con menos de **20 letras o cifras** (no cuentan los espacios, la puntuación ni los caracteres invisibles como U+200B, así que no se puede rellenar), no tiene `ignoreUntil`, lo tiene entre comillas o con hora, o caduca a **más de 90 días** de hoy. Funciona por **lista blanca**: rechaza cualquier clave que no sea `IgnoredVulns` (con solo `id`, `reason` e `ignoreUntil`), así que caen `PackageOverrides`, cualquier opción futura para ignorar en bloque y las variantes con otras mayúsculas (`packageOverrides`, `ignoreuntil`), que OSV sí acepta porque su lector de TOML no distingue mayúsculas en los campos. Una excepción ya caducada solo da un aviso: OSV ya no la aplica. Los textos sacados del `.toml` (claves, ids) salen en los mensajes con `ascii()` (entre comillas y con `\n`, `​` o `K` a la vista) y cada anotación se escapa como pide GitHub (`%`→`%25`, `\r`→`%0D`, `\n`→`%0A`): si no, un `id` con un salto de línea partiría la anotación y su segunda línea podría ser un comando inyectado. Probarlo: `python3 .github/scripts/validar_osv_toml.py osv-scanner.toml`. `npm audit` no tiene lista de excepciones: si una alta de producción no tiene arreglo, se fuerza la versión con `overrides` o se documenta y se decide.

**Sobrescrituras de versión en `streambox/pom.xml`: hoy ninguna.** El primer escaneo encontró 17 vulnerabilidades en transitivas que llegaban a producción (Tomcat 11.0.24, Jackson 2.21.5 y 3.1.5, gestionadas por Spring Boot 4.1.1). Se taparon de forma temporal con `tomcat.version`, `jackson-2-bom.version` y `jackson-bom.version`, junto con una regla de `maven-enforcer-plugin` que rompía el build al cambiar el padre. Spring Boot 4.1.2 ya gestiona esas mismas versiones (Tomcat 11.0.27, Jackson 2.21.7 y 3.1.7), así que las propiedades y la regla se quitaron.

**Si vuelve a hacer falta una.** Sobrescribir la propiedad de `spring-boot-dependencies` cambia a la vez **todos** los artefactos del grupo, sin mezclar versiones. Solo subidas de parche, y la versión más reciente con al menos 7 días publicada (el mismo criterio que el `cooldown` de Dependabot). Compruébalo con `./mvnw dependency:list | grep -iE "jackson|tomcat"` (`jackson-annotations` sale como `2.21`, sin parche: es el esquema de versiones de Jackson desde la 2.20, no una mezcla). **Hay que quitarla** cuando el padre gestione esa versión o una mayor (búscalo en su `spring-boot-dependencies-X.pom`): si se queda, gana a la del padre y podría dejarnos en una versión más antigua, porque Dependabot sube el padre pero no toca estas propiedades. Para que no dependa de acordarse, añade con ella una regla `requireProperty` del `maven-enforcer-plugin` sobre `project.parent.version` (fase `validate`), que hace fallar el build al cambiar el padre, y quítala con la última sobrescritura.

**Cómo ver los resultados.** En el log del job (tabla con paquete, versión, aviso y versión que lo arregla) y en **Security → Code scanning** del repositorio: las alertas de CodeQL y de OSV-Scanner (filtro `tool:CodeQL` o `tool:osv-scanner`), con la línea afectada, la explicación y el botón para descartarlas con un motivo (falso positivo, no se usa...). En un pull request, las alertas nuevas salen también como comentarios en el código.

**Por qué CodeQL no rompe el CI.** Tiene falsos positivos y lo razonable es revisarlos uno a uno, no bloquear todo hasta descartarlos. Para que bloquee, la forma limpia es una regla del repositorio y no el workflow: *Settings → Rules → Rulesets → New branch ruleset* sobre `main` → **Require code scanning results** con CodeQL (y OSV-Scanner si se quiere), umbral *Security alerts: High or higher*. Así no se puede fusionar un pull request que **introduce** una alerta alta, y las existentes no bloquean el resto del trabajo.

**Lo que hay que activar en GitHub** (una vez, en *Settings → Advanced Security*, antes llamado *Code security and analysis*): *Dependency graph*, *Dependabot alerts* y *Dependabot security updates* (pull requests automáticos que arreglan una vulnerabilidad sin esperar al lunes), y comprobar que *Code scanning* no tiene activada la configuración por defecto (*default setup*) de CodeQL, que chocaría con este workflow (*advanced setup*). Las ejecuciones programadas se desactivan solas si el repositorio pasa 60 días sin actividad; se reactivan en la pestaña Actions.

**Fuera de alcance:** los paquetes del sistema de las imágenes Docker (Alpine, Debian) no se escanean; Dependabot ya propone los parches de las imágenes base.

**Probarlo en local** (desde la raíz, con Docker en marcha; en Git Bash, con `MSYS_NO_PATHCONV=1` y las rutas que se montan en Windows, p. ej. `"$(pwd -W)"`). No montes el repositorio entero en un contenedor: por eso actionlint y zizmor reciben solo `.github` y OSV una copia sacada de git:

```bash
docker run --rm -v "$PWD/.github:/repo/.github:ro" -w /repo rhysd/actionlint:1.7.12 .github/workflows/ci.yml .github/workflows/seguridad.yml
docker run --rm -v "$PWD/.github:/repo/.github:ro" ghcr.io/zizmorcore/zizmor:1.31.0 --offline --persona=pedantic /repo/.github/workflows
(cd frontend && npm audit --package-lock-only --omit=dev --audit-level=high && npm audit --package-lock-only --audit-level=critical)
python3 .github/scripts/validar_osv_toml.py osv-scanner.toml
# OSV con el MISMO script que el CI, sobre una copia limpia de lo que hay en git (sin archivos
# ignorados como application-local.properties) más los cambios sin commit que quieras probar:
mkdir -p /tmp/sb && git archive HEAD | tar -x -C /tmp/sb && cp osv-scanner.toml /tmp/sb/ && cp streambox/pom.xml /tmp/sb/streambox/
OSV_IMAGEN="$(grep -oE 'ghcr\.io/google/osv-scanner-action:v[0-9.]+@sha256:[0-9a-f]{64}' .github/workflows/seguridad.yml)" \
  bash .github/scripts/osv-escanear.sh /tmp/sb /tmp/sb-osv
echo "código: $?"   # 0 = limpio, 1 = vulnerabilidades o escaneo incompleto (lo dice el ::error::)
```

Para comprobar que falla cerrado, repite la última orden con Maven Central bloqueado: pon delante en el `PATH` un `docker` de prueba que añada `--add-host repo.maven.apache.org:127.0.0.1` (o `--network none`) a cada `docker run` (en Git Bash, la carpeta en el `PATH` con la forma `/c/...`: con `C:/...` los dos puntos la parten y se usa el `docker` real sin avisar). Debe salir con 1, con el error «El escaneo de OSV-Scanner NO se completó» y sin `results.sarif`. Para la comprobación en positivo: borra de la copia `frontend/package-lock.json` (o `streambox/pom.xml`), o usa un `docker` de prueba que añada `--no-resolve` detrás de `scan source` (simula que las transitivas dejan de resolverse sin error); debe salir con 1, con el error «El escaneo no analizó todos los manifiestos exigidos» y sin `results.sarif`.

#### Dependabot (`.github/dependabot.yml`)

Cada lunes revisa Maven, npm, las *actions*, las imágenes de los Dockerfile y las del compose (PostgreSQL y Mailpit: el ecosistema `docker-compose` lee todas las `image:` del archivo, sin listarlas).

- **Agrupa** las versiones menores y los parches para no llenar el repositorio de pull requests. Las mayores llegan en su propio pull request, y el CI dice cuánto rompen.
- **Ignora las mayores** que el CI no puede validar o que exigen cambios coordinados:
  - **PostgreSQL**: el CI arranca con una base vacía y daría verde mientras tu volumen real no arrancaría, porque pasar de una mayor a otra exige `pg_upgrade`.
  - **Java, Node, Maven y `@types/node`**: su versión está repetida en varios archivos.
- **Ignora también las «menores» de `eclipse-temurin`**, que en Java no existen (la 21 es siempre `21.0.N`): Dependabot junta la versión de Alpine con la de Java, lee la etiqueta flotante `21-jre-alpine-3.24` como «21.3.24», más nueva que la exacta `21.0.12.1_1-jre-alpine-3.24`, y proponía cambiar una por otra (una imagen que deja de ser reproducible). Los parches exactos (`21.0.13_9-…`) siguen llegando.
- Espera **7 días** antes de proponer una versión nueva de npm, Maven, una *action* o Mailpit (imagen de un desarrollador, no oficial, que publica casi cada semana), por si la versión resulta secuestrada. Las imágenes oficiales (PostgreSQL y las bases de los Dockerfile) van sin espera: lo urgente es tener sus parches de seguridad.
- **La imagen de compilación del backend no está fijada hasta el parche** (`maven:3.9-eclipse-temurin-26` solo fija Maven 3.9 y Temurin 26), a diferencia de las demás; no llega a la imagen final, que es la del JRE.

---

## 5. Base de datos y Flyway

### 5.1 Las tablas

```mermaid
erDiagram
    users ||--o{ user_favorite_movies : "tiene en su lista"
    movies ||--o{ user_favorite_movies : "está en listas"
    movies ||--o{ movie_genres : "tiene"
    genres ||--o{ movie_genres : "clasifica"
    users ||--o{ user_liked_movies : "le gusta (V8)"
    movies ||--o{ user_liked_movies : "gusta a"
    users ||--o{ user_favorite_genres : "sus gustos (V11)"
    genres ||--o{ user_favorite_genres : "elegido por"

    users { bigint id PK
            varchar username UK
            varchar email UK
            varchar password
            varchar role
            varchar avatar "opcional (V7)"
            timestamptz email_verified_at "NULL = pendiente (V9)"
            timestamptz genres_onboarded_at "NULL = pregunta pendiente (V11)"
            int token_version "revocación de los JWT de acceso (V12)"
            timestamptz created_at }
    movies { bigint id PK
             varchar title
             varchar description
             int duration
             int release_year
             varchar image_url
             varchar video_url "opcional (V6)"
             varchar trailer_url "opcional, solo YouTube (V6)"
             timestamptz created_at }
    genres { bigint id PK
             varchar name UK }
    movie_genres { bigint movie_id PK
                   bigint genre_id PK }
    user_favorite_movies { bigint user_id PK
                           bigint movie_id PK }
    user_liked_movies { bigint user_id PK
                        bigint movie_id PK
                        timestamptz created_at }
    user_favorite_genres { bigint user_id PK
                           bigint genre_id PK
                           timestamptz created_at }
```

Hay dos relaciones **muchos a muchos**, y cada una necesita una **tabla de unión**:

- `movie_genres`: una película tiene varios géneros y un género tiene varias películas.
- `user_favorite_movies`: la «Mi lista» de cada usuario.

En las tablas de unión, la **clave primaria es la pareja** `(movie_id, genre_id)` o `(user_id, movie_id)`. Eso hace imposible, a nivel de base de datos, que una película esté dos veces en la lista del mismo usuario.

Las **series** (migración `V3`) tienen tablas propias con la misma estructura: `series`, `series_genres`, `episodes` y `user_favorite_series`. Se explican en el capítulo 15 bis.

**Vídeo y tráiler (migración `V6`).** StreamBox no aloja vídeos, así que el vídeo del contenido es **opcional**: `movies.video_url` y `episodes.video_url` admiten `NULL`. El tráiler va en su propia columna, `movies.trailer_url` y `series.trailer_url` (los episodios no tienen tráiler: es de la serie), también opcional y **siempre un vídeo de YouTube normalizado** (`https://www.youtube.com/watch?v=<id de 11 caracteres>`), cosa que exige un `CHECK` (sección 5.4, «V6»).

**Icono de perfil (migración `V7`).** `users.avatar` (`VARCHAR(32)`, opcional) guarda la **clave** del avatar predefinido que eligió el usuario (`rocket`, `cat`...), nunca una imagen ni una URL; `NULL` significa que la interfaz muestra la inicial. La lista de claves válidas la valida el backend; la base de datos solo exige el formato de clave (sección 5.4, «V7»).

**«Me gusta» (migración `V8`).** `user_liked_movies (user_id, movie_id, created_at)` y `user_liked_series (user_id, series_id, created_at)`: qué títulos le gustan a cada usuario y **cuándo** le gustaron. Son tablas de unión como las de «Mi lista», pero con un significado distinto («Mi lista» = quiero verla; «Me gusta» = la vi y me gustó), y por eso van aparte: así un título puede gustar sin estar en «Mi lista». Clave primaria `(user_id, <título>_id)` y las dos claves foráneas con `ON DELETE CASCADE` (borrar un usuario o un título borra sus «me gusta»). `created_at` lo escribe la aplicación (no hay `DEFAULT`), ordena la sección «Te gusta» del perfil y es el dato que necesitaría un recomendador futuro. Sus consultas, en §14.8.

La tabla **`refresh_tokens`** (migración `V4`) guarda las sesiones renovables (capítulo 10): una fila por *refresh token*, con su usuario (`ON DELETE CASCADE`: borrar un usuario revoca sus sesiones), el **SHA-256** del token (`token_hash`, `UNIQUE`; nunca el token en claro: un `CHECK` exige 64 caracteres hexadecimales en minúsculas, así que guardar el token por error falla en vez de pasar en silencio), la familia de rotación (`family_id`, `UUID`), sus caducidades (`expires_at` y el tope de la familia `family_expires_at`) y, al rotar, `revoked_at` y `replaced_by_id` (el sucesor, `ON DELETE SET NULL`). Decisiones:

- `created_at` **no** usa `@CreationTimestamp`: lo pone el servicio con el mismo `Clock` que `expires_at`, porque un `CHECK` compara las dos columnas y mezclar el reloj del sistema con el fijo de los tests lo haría fallar.
- `RefreshTokenRepository.findByTokenHashForUpdate` usa **bloqueo pesimista** (`FOR NO KEY UPDATE` en PostgreSQL): dos refresh simultáneos del mismo token (dos pestañas) se ponen en fila y solo uno rota. Exige estar dentro de una transacción (`Propagation.MANDATORY`). Probado contra PostgreSQL real (`PostgresRefreshTokenIntegrationTest`): sin el `@Lock`, el test ve dos rotaciones.
- Sin índices para la limpieza periódica (tabla pequeña; cada índice encarece cada refresh). Si crece, se añaden en una migración nueva.

**Verificación del correo (migración `V9`).** `users.email_verified_at` (`TIMESTAMP WITH TIME ZONE`, opcional, sin `DEFAULT`) dice desde cuándo el email de la cuenta cuenta como verificado; `NULL` = cuenta **pendiente** (se registró y no ha pulsado el enlace). En Java, `User.isEmailVerified()`. La tabla **`account_tokens`** guarda los tokens de un solo uso de una cuenta: `user_id` (`ON DELETE CASCADE`), `purpose` (`VARCHAR(32)`, un `CHECK` que admite `EMAIL_VERIFICATION` y, desde la `V10`, `PASSWORD_RESET`, el enlace de «He olvidado mi contraseña»), `token_hash` (SHA-256 en hexadecimal, `UNIQUE` y con el mismo `CHECK` de formato que `refresh_tokens`), `created_at`, `expires_at` y `used_at` (`NULL` mientras se puede usar). Entidad `AccountToken` (+ enum `AccountTokenPurpose`) y `AccountTokenRepository`; detalles en §5.4, «V9».

**Géneros favoritos, «Tus gustos» (migración `V11`).** `user_favorite_genres (user_id, genre_id, created_at)`: los géneros que el usuario dice que le gustan (de 3 a 5, regla del servicio, no de la base de datos). Clave primaria `(user_id, genre_id)` y las dos claves foráneas con `ON DELETE CASCADE`: borrar un usuario borra sus gustos, y borrar un género lo quita de los gustos de todos **sin impedir el borrado** (solo lo impiden las películas y series que lo usan). Sin entidad JPA, como los «me gusta»: SQL nativo en `GenreRepository` (§14.8). Cada género favorito pesa como 2 «me gusta» en las recomendaciones (§14.8). `users.genres_onboarded_at` (`TIMESTAMP WITH TIME ZONE`, opcional, sin `DEFAULT`) dice cuándo se cerró la **pregunta de bienvenida** («¿qué géneros te gustan?», tanto si eligió como si pulsó «Ahora no»); `NULL` = aún no se le ha hecho. Detalles en §5.4, «V11».

**Progreso de visionado (migración `V14`).** `user_movie_progress (user_id, movie_id, position_seconds, duration_seconds, updated_at)` y `user_episode_progress` (igual, con `episode_id`): por qué segundo va cada usuario en cada título, para «Reanudar» y «Seguir viendo». Una fila por usuario y título que se sobrescribe en cada guardado (no es un historial), con `CHECK` de posición y duración y cascadas. Sin entidad JPA: `WatchProgressRepository` con `JdbcClient`. La `V15` les añade `finished_at` (cuándo se terminó por primera vez: «visto» ya no se pierde al volver a verlo) y a `movies`/`episodes`, `subtitles_url`. Detalles en §5.4, «V14» y «V15», y en el capítulo 15 ter.

### 5.2 Las restricciones (y por qué están en la base de datos)

Están en `V1__create_schema.sql`:

| Restricción | Qué impide |
| :--- | :--- |
| `UNIQUE (username)`, `UNIQUE (email)`, `UNIQUE (name)` en géneros | Duplicados |
| `CHECK (role IN ('USER','ADMIN'))` | Roles inventados |
| `CHECK (duration > 0)`, `CHECK (release_year BETWEEN 1888 AND 2100)` | Datos absurdos |
| `NOT NULL` en todas las columnas obligatorias (desde la `V6`, `video_url` y `trailer_url` son opcionales; desde la `V7`, `avatar`) | Campos vacíos |
| `ck_movies_trailer_url`, `ck_series_trailer_url` (`V6`) | Un tráiler que no sea un vídeo de YouTube en la forma normalizada (el frontend lo incrusta en un `<iframe>`) |
| `ck_users_avatar` (`V7`) | Un avatar que no tenga forma de clave (vacío, mayúsculas, espacios, una URL, HTML); **no** comprueba la lista de avatares |
| `FOREIGN KEY ... ON DELETE CASCADE` | Al borrar una película o un usuario, desaparecen sus filas en las tablas de unión (también sus «me gusta», `V8`, en todas las bases) |
| `PRIMARY KEY (user_id, movie_id)` / `(user_id, series_id)` en `user_liked_*` (`V8`) | Dos «me gusta» del mismo usuario al mismo título |
| `PRIMARY KEY (user_id, genre_id)` en `user_favorite_genres` y sus dos `FOREIGN KEY ... ON DELETE CASCADE` (`V11`) | El mismo género dos veces en los gustos de un usuario, o un gusto de un género o un usuario inexistentes (borrar el género o el usuario arrastra sus filas) |
| `ck_account_tokens_purpose`, `ck_account_tokens_token_hash_format`, `ck_account_tokens_expires_at`, `ck_account_tokens_used_before_expiry` (`V9`; la `V10` amplía la lista de propósitos) | Un token de cuenta con un propósito desconocido, guardado en claro, que caduque al nacer o que se use después de caducar |
| `FOREIGN KEY` sin cascada en `movie_genres.genre_id` | No se puede borrar un género que alguna película usa |

**¿Por qué en la base de datos si Java ya valida?** Porque Java solo valida lo que entra por la API. Un script SQL, otra aplicación o un bug saltarían esas validaciones; la base de datos es la última defensa y siempre se cumple. Además, la base de datos resuelve bien las **condiciones de carrera** (dos peticiones a la vez), cosa que una comprobación en Java no puede (capítulo 15).

### 5.3 Los índices

Una clave primaria compuesta `(user_id, movie_id)` sirve para buscar por `user_id`, pero **no** por `movie_id` solo. Por eso V1 crea índices para las búsquedas por la segunda columna:

| Índice | Para qué consulta |
| :--- | :--- |
| `idx_movie_genres_genre_id` | Filtro por género en `/api/movies/search?genreId=` y «películas similares» (§14.6) |
| `idx_favorites_movie_id` | Borrar una película (encontrar sus favoritos) |
| `idx_movies_release_year` | Filtro por año |

La `V8` añade cuatro más (justificación en su cabecera y en §5.4, «V8»):

| Índice | Para qué consulta |
| :--- | :--- |
| `idx_liked_movies_movie_id`, `idx_liked_series_series_id` | Borrar un título: la cascada busca sus «me gusta» por la segunda columna de la PK (sin índice, PostgreSQL leería la tabla entera en cada borrado) |
| `idx_liked_movies_user_created_at`, `idx_liked_series_user_created_at` `(user_id, created_at DESC)` | Sección «Te gusta»: los de un usuario, del más reciente al más antiguo; «los N más recientes» se lee sin ordenar |

Y la `V9`, uno: `idx_account_tokens_user_purpose (user_id, purpose)`, para invalidar los tokens de una cuenta al reenviar el correo, saber si tiene uno vigente, contar los emitidos y la cascada al borrar el usuario. Buscar un token por su hash ya lo cubre el índice de `uk_account_tokens_token_hash`. La `V10` (restablecimiento de contraseña) no añade ninguno: sus consultas son las mismas, y la que invalida los tokens de **todos** los propósitos de una cuenta filtra solo por `user_id`, la primera columna de ese índice.

La `V11`, uno: `idx_favorite_genres_genre_id`, para la cascada al borrar un género (busca sus filas por la segunda columna de la PK; con 5 000 filas de ese género, 2 ms). Los gustos de un usuario, sustituirlos y su rama de los pesos de las recomendaciones usan la PK, que empieza por `user_id`.

### 5.4 Flyway: cómo se crea y evoluciona el esquema

Flyway es una herramienta que ejecuta scripts SQL **en orden y una sola vez**. Los scripts están en `streambox/src/main/resources/db/migration/` y se llaman `V<número>__<descripción>.sql`.

Al arrancar, Flyway:

1. Mira la tabla `flyway_schema_history` de la base de datos, donde apunta qué migraciones ya aplicó.
2. Ejecuta, en orden, las que falten.
3. Guarda en el historial cada migración aplicada junto a un **checksum** (una huella de su contenido).

**Regla de oro: nunca edites una migración ya aplicada**, ni siquiera un comentario. Flyway recalcula el checksum, ve que no coincide con el guardado y se niega a arrancar. Para cambiar algo, crea una migración nueva (la siguiente es `V12__...`; mira la carpeta por si ya hay más).

#### Callbacks: SQL que no es una migración (`afterMigrate`)

Además de las migraciones versionadas, Flyway ejecuta **callbacks**: scripts que se lanzan en un momento concreto del ciclo. `afterMigrate__*.sql` se ejecuta **después de cada `migrate`, aunque no hubiera nada que migrar**. No lleva versión, no queda en `flyway_schema_history` y no tiene checksum, así que se puede mejorar sin romper las bases ya migradas.

El proyecto tiene uno, **solo para PostgreSQL**, que cierra la API pública de Supabase (capítulo 4.5): `src/main/resources/db/callback/postgresql/afterMigrate__close_public_api.sql`. Se activa con

```properties
spring.flyway.locations=classpath:db/migration,classpath:db/callback/{vendor}
```

Spring Boot sustituye `{vendor}` por `postgresql` o `h2` según la base conectada. Con H2 (los tests) busca `db/callback/h2`, que no existe, y no ejecuta nada: ni `ENABLE ROW LEVEL SECURITY` ni los roles de Supabase existen allí. Con un PostgreSQL sin los roles `anon`/`authenticated` (docker compose, local) comprueba `pg_roles` y no hace nada.

Decisiones que merece la pena saber defender:

- **Idempotente**: solo hace `ALTER TABLE` donde RLS aún no está activo, porque ese comando pide un bloqueo exclusivo de la tabla y no se quiere pedir en cada arranque.
- **Sin `FORCE ROW LEVEL SECURITY`**: el propietario (el rol de la aplicación y de Flyway) debe seguir saltándose RLS.
- **Avisa en lugar de abortar si faltan permisos** (error `42501`): endurece algo que ya estaba abierto, no es un requisito de funcionamiento, y un fallo de permisos no se arregla reintentando; abortar convertiría un fallo de seguridad en una caída total. A cambio hay que vigilar el log. Cualquier otro error sí aborta.
- **No toca objetos de extensiones** (`pg_depend`, `deptype = 'e'`): no son de StreamBox y revocar sus funciones rompería la extensión.
- Se prueba contra PostgreSQL real (`PostgresPublicApiClosureIntegrationTest`, con roles al estilo Supabase y un propietario no superusuario) y las pruebas fallan si se quita el callback.

#### Adopción de bases antiguas (baseline)

Antes de Flyway, Hibernate creaba las tablas solo (`ddl-auto=update`). Para que esas bases antiguas sigan funcionando:

```properties
spring.flyway.baseline-on-migrate=true
spring.flyway.baseline-version=0
```

Si Flyway encuentra una base **con tablas pero sin historial**, la marca como «versión 0» (baseline) y aplica todas las migraciones encima (V3 y V4 solo crean tablas nuevas, sin `IF NOT EXISTS`; V5 añade funciones e índices; V6 añade columnas y mueve los tráileres; V7 añade `users.avatar`, vacía para los usuarios que ya existían; V8 crea las tablas de «me gusta», vacías y con cascada también en las bases adoptadas, porque son nuevas; V9 marca como verificadas las cuentas que ya existían y crea `account_tokens`, también con cascada; V10 solo amplía un `CHECK` de esa tabla, creada por la V9 en todos los casos; V11 cierra la pregunta de bienvenida de todas las cuentas que ya existían y crea `user_favorite_genres`, vacía y con cascada). Por eso V1 usa `CREATE TABLE IF NOT EXISTS` y `CREATE INDEX IF NOT EXISTS`: sobre una base antigua no falla, solo añade lo que falte.

> **Matiz importante.** En una base antigua, V1 solo añade los **índices**. Las tablas ya existían, así que `IF NOT EXISTS` no las toca y conservan sus claves foráneas **sin `ON DELETE CASCADE`** y **sin los `CHECK`**. Por eso `MovieService.deleteMovie` sigue borrando a mano los favoritos antes de borrar la película (`deleteFromAllFavorites`). Los tests de `PostgresBaselineAdoptionIntegrationTest` lo comprueban.

#### V2: fechas con zona horaria

V1 creó `created_at` como `TIMESTAMP` (sin zona). V2 lo cambia a `TIMESTAMP WITH TIME ZONE`, que guarda un **instante absoluto**. En Java se usa `Instant` (capítulo 6). Al convertir datos antiguos, PostgreSQL interpreta las horas existentes en la zona horaria de la sesión: `22:00` en Madrid queda como `20:00Z`.

#### V6: tráiler propio y vídeo opcional (una migración que mueve datos)

`V6__trailer_url_and_optional_video.sql` (SQL portable, en `db/migration`) nació de un problema real: un script de datos de un solo uso (ejecutado a mano en Supabase el 2026-10-16 para ampliar el catálogo) había guardado como `video_url` de cada película y de cada episodio el **tráiler** de YouTube, así que «Ver ahora» abría un tráiler y el botón mentía. La migración:

1. Añade `movies.trailer_url` y `series.trailer_url` (`VARCHAR(500)`, opcionales) y quita el `NOT NULL` de `movies.video_url` y `episodes.video_url` (`ALTER COLUMN ... DROP NOT NULL`, válido en los dos motores y también sobre el `NOT NULL` sin nombre de una base adoptada).
2. **Mueve los datos.** Una película cuyo `video_url` es exactamente `https://www.youtube.com/watch?v=<id>` pasa ese valor a `trailer_url` y deja `video_url` en `NULL`. Cada serie toma como `trailer_url` el enlace de ese tipo de su episodio con **temporada y número más bajos** (en los datos del autor todos los episodios llevan el mismo; si difirieran, así el resultado es determinista), y los episodios cuyo `video_url` es igual a ese tráiler se quedan sin vídeo. Un episodio con **otro** enlace de YouTube no se toca: podría ser un vídeo propio del episodio y no hay forma segura de saberlo.
3. Añade `ck_movies_trailer_url` y `ck_series_trailer_url`: el tráiler es `NULL` o tiene 43 caracteres, empieza por `https://www.youtube.com/watch?v=` y su id solo usa `[A-Za-z0-9_-]`. Como en V4, el juego de caracteres se comprueba con `TRANSLATE` (cada carácter válido pasa a `0` y solo un id válido queda en once ceros), porque las expresiones regulares no son portables entre PostgreSQL y H2. No se usa `LOWER` para acortar la lista: el signo Kelvin (U+212A) se convierte en una `k` ASCII al pasarlo a minúsculas y se colaría.

Decisiones que conviene saber defender:

- **Solo mueve lo que el `CHECK` acepta.** Una URL de YouTube con otra forma (`youtu.be/...`, `&t=10`, `http:`) se queda en `video_url`. Si la migración la moviera, la restricción la rechazaría, la migración fallaría y la aplicación no arrancaría sobre la base del autor. El administrador puede corregirlas desde el panel, donde la API sí normaliza esas formas.
- **Es segura sobre datos reales**: no borra filas ni columnas, ninguna URL se pierde (lo que sale de `video_url` queda en un `trailer_url`), todo va en una transacción (en PostgreSQL el DDL también es transaccional) y cada `UPDATE` solo toca filas aún sin mover.
- **No hay vuelta atrás de versión**: una aplicación anterior arrancaría (Hibernate no valida la nulabilidad ni las columnas que no conoce) pero no sabría nada de `trailer_url`.
- **Tests:** `TrailerUrlMigrationH2Test` y `PostgresTrailerUrlMigrationIntegrationTest` migran hasta la V5 (`target` de Flyway), insertan un escenario con casos que se mueven y que no (`TrailerUrlMigrationScenario`), aplican la V6 y comprueban fila a fila el resultado; el de PostgreSQL comprueba además que un fallo a mitad no deja nada movido y que el `CHECK` rechaza las mismas formas que en H2. `FlywaySchemaIntegrationTest` cubre columnas, nulabilidad y `CHECK` en H2. Esos dos tests migran hasta la V6 exacta (`target("6")`), así que no cambian al añadir migraciones posteriores.

#### V7: icono de perfil (`users.avatar`)

`V7__user_avatar.sql` (SQL portable, en `db/migration`) añade `users.avatar VARCHAR(32)`, opcional, para los **avatares predefinidos**: el usuario elige uno de una lista y solo se guarda su clave (`rocket`, `ghost`, `cat`...); el frontend la traduce a un icono y un color. `NULL` = sin avatar, se muestra la inicial. No toca ninguna fila: los usuarios que ya existían quedan con `NULL`.

Decisiones que conviene saber defender:

- **Sin `CHECK` con la lista de claves.** La lista blanca de avatares la valida el backend al recibir `PATCH /api/users/me`. Si además estuviera en la base de datos, añadir un avatar exigiría una migración y desplegar base y aplicación a la vez, para un dato que no afecta a ninguna relación. Y una clave que el backend deje de reconocer no rompe nada: el frontend muestra la inicial.
- **Pero sí un `CHECK` de formato** (`ck_users_avatar`): si hay avatar, son de 1 a 32 caracteres de `[a-z0-9-]`. Es la defensa en profundidad de la sección 5.2: ningún script ni fallo futuro del validador puede guardar una cadena vacía, una URL o HTML en un campo que la interfaz usa como clave, y cualquier avatar futuro con nombre en minúsculas y guiones cabe sin migración. Se comprueba con `TRANSLATE` (como en V4 y V6: cada carácter válido pasa a `0` y una clave válida queda en tantos ceros como su longitud) y sin `LOWER`, por el mismo motivo del signo Kelvin.
- **Tests:** `FlywaySchemaIntegrationTest` (H2) y `PostgresSchemaIntegrationTest` (PostgreSQL real, con su `SQLSTATE` 23514) prueban la columna y el `CHECK` con el mismo catálogo de casos (`migration.UserAvatarSchemaCases`); `PostgresBaselineAdoptionIntegrationTest` comprueba que una base adoptada recibe la columna vacía y el `CHECK`.

#### V8: «me gusta» (`user_liked_movies`, `user_liked_series`)

`V8__user_likes.sql` (SQL portable, en `db/migration`) **solo crea** dos tablas nuevas, vacías, con sus restricciones e índices: no toca ninguna fila ni columna existente, así que es segura sobre la base del autor. Como en V3, sin `IF NOT EXISTS` (ninguna base anterior las tenía; si alguien hubiera creado una a mano con otra forma, mejor que falle de forma visible) y con `ON DELETE CASCADE` también en las bases adoptadas. El callback de Supabase las cierra a la API pública en el mismo arranque.

Decisiones que conviene saber defender:

- **Dos tablas y no una con un «tipo».** Con `(user_id, title_type, title_id)` no habría clave foránea posible hacia dos tablas distintas, y la integridad y la cascada dependerían del código. Es el mismo motivo por el que hay `user_favorite_movies` y `user_favorite_series`.
- **Sin entidad JPA.** Como «Mi lista» de series, se manejan con SQL nativo en `MovieRepository`/`SeriesRepository` (`INSERT`/`DELETE` directos): no hay ninguna colección que cargar para dar un «me gusta», y la entidad `User` (que el filtro JWT lee en cada petición) no tiene por qué saber nada de ellos. El precio: Hibernate no valida estas tablas al arrancar (no las conoce); las validan los tests de esquema.
- **`created_at` sin `DEFAULT`.** Lo pasa el servicio (con su `Clock`), como el resto de fechas del esquema; así los tests fijan la hora y el orden no depende de la velocidad del test.
- **Tests:** `FlywaySchemaIntegrationTest` (H2: PK, tipo y nulabilidad de `created_at`, índices con su orden `DESC`, cascadas, duplicados, huérfanos), `PostgresSchemaIntegrationTest` (lo mismo con `pg_indexes` y los `SQLSTATE` reales), `PostgresBaselineAdoptionIntegrationTest` (una base adoptada recibe las tablas con cascada) y las consultas en `LikesQueryContract` (§14.8).

#### V9: verificación del correo (`users.email_verified_at`, `account_tokens`)

`V9__email_verification.sql` (SQL portable, en `db/migration`) prepara la verificación del correo al registrarse (una auditoría detectó que cualquiera podía registrarse con el email de otra persona). Hace tres cosas, en una sola transacción:

1. Añade `users.email_verified_at`, opcional y **sin `DEFAULT`**: una cuenta nueva nace pendiente (`NULL`). Un `DEFAULT` verificaría por error cualquier cuenta insertada sin pasar por el registro.
2. **Marca como verificadas solo las cuentas `ADMIN` que ya existían** (`UPDATE users SET email_verified_at = CURRENT_TIMESTAMP WHERE role = 'ADMIN' AND email_verified_at IS NULL`); **las `USER` existentes quedan pendientes**. Es una decisión del autor: quiere probar el flujo de verificación con las cuentas reales de su base de desarrollo. Esas cuentas no quedan bloqueadas para siempre: el login las rechaza con el mismo 401 que una contraseña incorrecta (capítulo 10.4, punto 6), pero desde el propio login se pide un enlace nuevo con «Reenviar el correo» (`POST /api/auth/email-verification/resend`; en `dev`, sin servidor de correo, el enlace sale en el log). El ADMIN sí queda verificado porque, si no, el administrador no podría entrar a gestionar la aplicación. **Riesgo en un despliegue real:** sobre una base con usuarios de verdad, esta migración obligaría a todos a verificar su correo al volver (y quien tuviera un buzón que ya no existe se quedaría fuera); en ese caso lo normal sería verificar a todas las cuentas existentes, y se haría en una migración nueva, nunca editando esta ya aplicada. Se usa `CURRENT_TIMESTAMP` y no `created_at`: `created_at` afirmaría una verificación el día del alta que nunca ocurrió; el instante de la migración dice la verdad (los ADMIN pasaron a contar como verificados por decisión del proyecto) y, como en una sentencia es un único valor, todos comparten el mismo instante y se localizan con un `WHERE`.
3. Crea `account_tokens` (columnas en §5.1).

Decisiones que conviene saber defender:

- **Una tabla genérica con `purpose`**, no una tabla por tipo de enlace: «He olvidado mi contraseña» necesita exactamente lo mismo (token de un solo uso, hash, caducidad, consumo atómico). Añadir un propósito = migración que sustituye `ck_account_tokens_purpose` + valor nuevo en `AccountTokenPurpose`. Todas las consultas filtran por propósito: un token de un tipo nunca sirve para otro.
- **Solo el hash** (SHA-256, como los *refresh tokens*): quien lea la tabla o una copia de seguridad no puede verificar cuentas ajenas. El `CHECK` de formato hace que guardar el token en claro por error falle.
- **Consumo atómico.** `AccountTokenRepository.consume(hash, purpose, now)` es un único `UPDATE ... SET used_at = :now WHERE token_hash = :hash AND purpose = :purpose AND used_at IS NULL AND expires_at > :now` que devuelve las filas afectadas (1 = válido). Si el servicio leyera el token, lo comprobara en Java y luego lo marcara, dos confirmaciones simultáneas lo gastarían dos veces; con el `UPDATE`, PostgreSQL bloquea la fila, el segundo espera al primero y vuelve a evaluar el `WHERE` sobre la fila ya actualizada (0 filas). Es `Propagation.MANDATORY`: debe ir en la misma transacción que `UserRepository.markEmailVerified`, para que el token y la verificación se confirmen o se deshagan juntos.
- **Reenviar marca, no borra.** `invalidateActiveTokens` pone `used_at` a los tokens vigentes de la cuenta: siguen contando en `countIssuedSince` (límite de correos por buzón) hasta que los borre la limpieza (`deleteExpired`). `ck_account_tokens_used_before_expiry` (`used_at < expires_at`) deja en la base de datos la regla «un token caducado no se usa».
- **Sin `UNIQUE` de «un token vigente por cuenta»**: «vigente» depende de la hora y un índice parcial (`WHERE used_at IS NULL`) no existe en H2. Lo garantiza el servicio invalidando los anteriores al emitir uno.
- **Sustituir una cuenta pendiente caducada**: `UserRepository.deleteIfEmailNotVerified(id)` borra solo si `email_verified_at IS NULL` en la propia sentencia (si alguien la verificó entretanto, no la borra) y sus tokens caen en cascada.
- **Una entidad (`AccountToken`) y no solo SQL nativo** como los «me gusta»: emitir es un `INSERT` de varias columnas que `save` hace bien, y así Hibernate valida la tabla al arrancar. Lo que decide algo (consumir, invalidar) son sentencias JPQL que no cargan la entidad. Esas sentencias **no vacían la sesión** (`clearAutomatically = false`), para no desacoplar el `User` que el servicio tenga cargado; `deleteIfEmailNotVerified` sí la vacía, porque la entidad borrada no debe seguir viva mientras se crea la nueva con el mismo email.
- **Riesgos:** las cuentas `USER` existentes pasan a estar pendientes (punto 2): no pierden datos, pero no entran hasta verificar el correo. El `UPDATE` solo reescribe las filas `ADMIN` (milisegundos). Una versión anterior de la aplicación arrancaría sobre este esquema, pero crearía cuentas con `email_verified_at = NULL` que la nueva trataría como pendientes.
- **Tests:** `FlywaySchemaIntegrationTest` (H2: columnas, índice, cascada, `CHECK`, unicidad), `migration.EmailVerificationMigrationH2Test` y `PostgresEmailVerificationMigrationIntegrationTest` (parten de una base con cuentas en la V8 —escenario común `EmailVerificationMigrationScenario`— y comprueban que solo las dos `ADMIN` quedan verificadas, con el mismo instante, que las dos `USER` quedan pendientes —fallan tanto si se marca a todas como si no se marca a ninguna— y que nada más cambia; el de PostgreSQL, además, que un fallo a mitad no deja nada a medias), `repository.AccountTokenRepositoryIntegrationTest` (consultas en H2: consumo, caducado en el límite exacto, ya usado, invalidado, transacción obligatoria, sustitución de una cuenta pendiente), `PostgresAccountTokenIntegrationTest` (tipos, índices, cada `CHECK` con su `SQLSTATE`, cascada y **consumo concurrente real**: un segundo `UPDATE` espera al primero y no gasta el token; con ocho hilos a la vez, solo uno gana) y `PostgresBaselineAdoptionIntegrationTest` (en una base adoptada, el ADMIN queda verificado y la USER, pendiente). En H2, el test de migración usa una sola conexión (`SingleConnectionDataSource`): con una conexión nueva por operación, H2 2.x falla al comprobar `ck_users_role` («The database has been closed») porque la restricción conserva la sesión cerrada de Flyway; no afecta a la aplicación, cuyo pool mantiene viva esa conexión.

#### V10: enlaces de «He olvidado mi contraseña» (`PASSWORD_RESET`)

`V10__password_reset_tokens.sql` (SQL portable, en `db/migration`) es el ejemplo de manual de «añadir un propósito» que dejó preparado la V9: **solo sustituye `ck_account_tokens_purpose`**, que pasa a admitir `('EMAIL_VERIFICATION', 'PASSWORD_RESET')`. En Java, el valor nuevo `AccountTokenPurpose.PASSWORD_RESET`. No crea tablas, columnas ni índices.

```sql
ALTER TABLE account_tokens DROP CONSTRAINT ck_account_tokens_purpose;
ALTER TABLE account_tokens ADD CONSTRAINT ck_account_tokens_purpose
    CHECK (purpose IN ('EMAIL_VERIFICATION', 'PASSWORD_RESET'));
```

Decisiones que conviene saber defender:

- **La misma tabla, no otra.** Un enlace de restablecimiento es exactamente un token de cuenta: aleatorio, solo su SHA-256 en la base, caducidad, un solo uso y consumo atómico (`consume`). La diferencia (caduca en 1 hora en vez de 24) la decide el servicio al emitirlo; los `CHECK` de fechas valen para cualquier duración.
- **El `CHECK` sigue siendo una lista cerrada** (al contrario que el avatar de la V7): un propósito mal escrito (`password_reset`, con un espacio) guardaría tokens que ninguna consulta encontraría. Cada propósito futuro = otra migración como esta.
- **Mismo nombre, dos sentencias.** Se borra y se vuelve a crear con el mismo nombre para que los errores y los tests que lo buscan por nombre no cambien. No es un único `ALTER TABLE` con las dos acciones separadas por comas porque H2 no admite esa forma. En PostgreSQL Flyway ejecuta las dos en una transacción, así que la tabla nunca queda sin restricción.
- **Los propósitos no se mezclan.** Todas las consultas de `AccountTokenRepository` que deciden si un token vale filtran por propósito: un enlace de verificación no sirve para cambiar la contraseña, gastarlo por error con el propósito equivocado no lo inutiliza, y reenviar la verificación no anula un restablecimiento en curso (ni al revés). Las únicas que no filtran lo hacen a propósito: `deleteExpired` (un caducado no sirve, sea del tipo que sea) e `invalidateAllActiveTokens(userId, now)`, nueva con esta migración, que invalida en un solo `UPDATE` los vigentes de **todos** los propósitos de una cuenta (lo que se hace al fijar una contraseña nueva; así un propósito futuro también queda cubierto sin tocar el servicio).
- **Riesgos:** ninguno para los datos. No modifica ni borra filas; el `ADD CONSTRAINT` comprueba las existentes y todas cumplen, porque la restricción anterior solo admitía `EMAIL_VERIFICATION`, que sigue en la lista. En PostgreSQL bloquea `account_tokens` mientras la recorre (una tabla pequeña: milisegundos). Una versión anterior de la aplicación seguiría arrancando (Hibernate no valida los `CHECK`) y sus consultas, que filtran por propósito, no verían las filas `PASSWORD_RESET`; solo un `findAll` de `AccountToken` fallaría al leer un valor del enum que no conoce.
- **Tests:** `FlywaySchemaIntegrationTest` (H2: la V10 está aplicada, queda **un solo** `ck_account_tokens_purpose` junto a los demás `CHECK` de la V9, admite los dos valores y rechaza variantes como `password_reset` o `PASSWORD_RESET ` y propósitos sin migración; un token de restablecimiento cumple las mismas reglas de hash, fechas y cascada), `repository.AccountTokenRepositoryIntegrationTest` (apartado «Propósitos»: consumir con el propósito equivocado no gasta el token, invalidar uno no toca el otro, `hasActiveToken`, `countIssuedSince` y `existsBy…CreatedAtLessThanEqual` son por propósito, `invalidateAllActiveTokens` abarca los dos y nada más), `PostgresAccountTokenIntegrationTest` (definición real del `CHECK` en `pg_constraint`, validada, con exactamente dos literales; lo mismo de las consultas con `timestamptz` reales) y la lista de versiones de `PostgresSchemaIntegrationTest` y `PostgresBaselineAdoptionIntegrationTest`.

#### V11: géneros favoritos (`user_favorite_genres`, `users.genres_onboarded_at`)

`V11__user_favorite_genres.sql` (SQL portable, en `db/migration`) resuelve el **arranque en frío** de las recomendaciones: hasta ahora solo partían de los «me gusta», así que una cuenta nueva no veía ninguna hasta marcar alguno. Si al empezar elige sus géneros favoritos, las tiene desde el primer minuto. En una sola transacción:

1. Añade `users.genres_onboarded_at`, opcional y **sin `DEFAULT`**: una cuenta nueva nace con la pregunta de bienvenida pendiente (`NULL`). Un `DEFAULT` la cerraría también para las cuentas nuevas y nadie vería nunca la pregunta.
2. **La rellena con `CURRENT_TIMESTAMP` en todas las cuentas que ya existían** (`UPDATE users SET genres_onboarded_at = CURRENT_TIMESTAMP WHERE genres_onboarded_at IS NULL`), USER y ADMIN, verificadas o pendientes. Decisión del autor: quien ya usaba la aplicación no debe encontrarse una pantalla de bienvenida al volver; solo verá una tarjeta en el inicio que lo invita a elegir sus gustos desde el perfil. Consecuencia conocida: una cuenta registrada justo antes de la migración y aún sin confirmar tampoco verá la pregunta (verá la tarjeta). Como en la V9, `CURRENT_TIMESTAMP` y no `created_at` (la pregunta no existía el día del alta) y, al ser un único valor por sentencia, todas comparten el mismo instante.
3. Crea `user_favorite_genres` (columnas en §5.1) y el índice `idx_favorite_genres_genre_id` (§5.3).

Decisiones que conviene saber defender:

- **Una tabla de unión y no una columna** (p. ej. una lista de ids en texto en `users`): así cada gusto tiene una clave foránea de verdad, la base de datos rechaza ids inventados y borra el gusto al borrar el género.
- **El límite de 3 a 5 no está en la base de datos.** Es una regla de producto que puede cambiar, no de integridad, y exigirla haría falta un *trigger* (un `CHECK` no puede contar filas de otra tabla), que tampoco sería portable a H2. Lo que sí garantiza la base de datos es que dos `PUT` simultáneos no mezclen sus listas: el servicio, tras validar, bloquea la fila del usuario (`UserRepository.findForUpdateById`, `SELECT … FOR UPDATE`) hasta el final de la transacción. Hasta el 2026-11-08 el cerrojo lo ponía `markGenresOnboarded`, un `UPDATE` que siempre tocaba la fila; desde que un `PUT` que no cambia nada ya no escribe (BAJA-1, §14.9), el cerrojo tiene que ser una lectura. El segundo `PUT` espera, y su `DELETE` (una sentencia nueva) ya ve y borra lo que insertó el primero. Sin ese cerrojo, el segundo no veía las filas aún sin confirmar del primero y la lista acababa con los seis géneros de las dos peticiones (lo prueba `PostgresFavoriteGenresIntegrationTest`).
- **Sin entidad JPA**, como los «me gusta» (V8): `GenreRepository` (porque los listados devuelven `Genre`) y `UserRepository` (lo que pregunta por la cuenta), con SQL nativo. `User` solo gana el campo `genresOnboardedAt`; con `@DynamicUpdate`, guardar otros cambios del usuario con ese campo desfasado en memoria no lo devuelve a `null`.
- **Cascada también hacia `genres`**: un género que solo está en los gustos de alguien se puede borrar (`GenreService` sigue contando solo películas y series); en la práctica un género borrable no tiene títulos, así que tampoco aportaba nada a las recomendaciones.
- **Riesgos:** modifica todas las filas de `users`, pero solo para rellenar la columna nueva; ningún otro dato cambia. En Supabase, todas las cuentas existentes (también el ADMIN) quedarán con la pregunta cerrada y el instante del primer arranque con esta versión. El `UPDATE` reescribe una vez cada fila de `users` (milisegundos con pocas cuentas). Una versión anterior de la aplicación seguiría arrancando (Hibernate no valida columnas ni tablas que no conoce).
- **Tests:** `FlywaySchemaIntegrationTest` (H2: columna opcional sin `DEFAULT`, una cuenta nueva nace con `NULL`, columnas, PK, índice, cascadas, duplicados, huérfanos y fecha obligatoria), `migration.FavoriteGenresMigrationH2Test` y `PostgresFavoriteGenresMigrationIntegrationTest` (parten de una base con cuatro cuentas en la V10 —escenario común `FavoriteGenresMigrationScenario`—: todas quedan con la pregunta cerrada, con el mismo instante y posterior al alta, nada más cambia y una cuenta creada después nace con `NULL`; el de PostgreSQL, además, que un fallo a mitad no deja nada a medias), `PostgresSchemaIntegrationTest` (tipos reales, `pg_indexes`, `SQLSTATE` de cada restricción), `PostgresBaselineAdoptionIntegrationTest` (una base adoptada recibe la tabla con cascada y sus dos cuentas quedan con la pregunta cerrada) y las consultas en `FavoriteGenresQueryContract` (§14.8).

#### V12: `users.token_version` (revocar al momento los JWT de acceso)

`V12__user_token_version.sql` (SQL portable, en `db/migration`) añade `users.token_version INTEGER DEFAULT 0 NOT NULL` y el `CHECK ck_users_token_version (token_version >= 0)`. Todas las cuentas existentes quedan en 0; no se borra ni se cambia nada más (en PostgreSQL 11+ un `ADD COLUMN` con `DEFAULT` constante solo toca metadatos).

- **Para qué:** cada JWT de acceso lleva la versión de su cuenta en el claim `ver` y el filtro lo rechaza si ya no coincide (10.4 bis, «Revocación inmediata»). Subir la versión anula de golpe todos los JWT emitidos antes.
- **`User.tokenVersion` sin setter y con `updatable = false`:** ningún DTO ni mapper puede asignarlo, y ni `save` ni el *dirty checking* lo incluyen nunca en un `UPDATE`. Así nadie puede bajar la versión ni perder un incremento con el patrón «leer, sumar, guardar». Al insertar sí se escribe (0).
- **`UserRepository.incrementTokenVersion(userId)`:** `token_version = token_version + 1` en una sola sentencia (atómica: dos revocaciones simultáneas suman 2), con `flushAutomatically` y **sin** `clearAutomatically` (vaciar la sesión desacoplaría las entidades de quien llama). Consecuencia: un `User` ya cargado conserva en memoria la versión vieja, así que **para emitir un JWT tras un incremento se lee con `findTokenVersionById`**, una consulta escalar que va a la base de datos.
- **Por qué un número y no comparar fechas con el `iat`:** el `iat` tiene precisión de segundos (un token emitido en el mismo segundo que el cambio quedaría en el aire) y un contador no depende del reloj.
- **Tests:** `FlywaySchemaIntegrationTest` (columna, `NOT NULL`, `DEFAULT 0`, `CHECK`), `UserTokenVersionRepositoryIntegrationTest` (incremento, cuenta inexistente, entidad bloqueada, una copia antigua guardada no deshace el incremento, sin setter), `PostgresSchemaIntegrationTest` y `PostgresTokenVersionIntegrationTest` (8 transacciones a la vez suman 8).

#### V13: `username_reservations` (reservas de nombre que sobreviven a un reinicio)

`V13__username_reservations.sql` (SQL portable) crea dos tablas para la reserva de nombre del registro (10.5, «El oráculo del nombre y la reserva»):

- **`username_reservations`**: `username` (clave primaria), `created_at` y `expires_at` (`CHECK expires_at > created_at`, índice por `expires_at` para la purga). Una sola fila por nombre: así la base de datos garantiza **una sola caducidad**, también con dos registros simultáneos (el segundo `INSERT … ON CONFLICT DO NOTHING` espera al primero y no inserta nada). Con una única tabla de dueños cada fila llevaría su propia caducidad y dos registros a la vez podían dejar dos distintas.
- **`username_reservation_owners`**: `username` + `email_hash` (clave primaria), con clave ajena **en cascada** a la reserva. Se guarda solo el **SHA-256 del email normalizado** (formato comprobado con un `CHECK`, el truco de `TRANSLATE` de la V4 y la V9): basta con comparar por igualdad, así que no hace falta guardar el email en claro.
- **Sin clave ajena a `users`, a propósito:** si la reserva se borrara con la cuenta pendiente, el nombre quedaría libre en un caso y ocupado en el otro: el mismo oráculo.
- **Acceso:** `repository/UsernameReservationRepository` (`JdbcClient`, sin entidad JPA: solo hay preguntas de sí o no y una escritura atómica). «Ahora» lo pasa siempre el llamador (el `Clock` de la aplicación), nunca `now()` de la base de datos, para que los tests controlen el tiempo. `reserve` **reclama** el nombre (`claim`: borra la reserva caducada de ese nombre, `INSERT … ON CONFLICT DO NOTHING` y, si no la creó, `SELECT … FOR UPDATE`, con hasta 3 reintentos si desapareció) y añade el dueño, dentro de la transacción del registro: si el registro falla, no queda nada. Como la fila queda bloqueada hasta el commit, sirve de cerrojo del nombre (10.5) y la limpieza no puede borrarla entre la reserva y el dueño (antes eso daba un 500 por la clave ajena). `lock`/`deleteLock` (`Propagation.MANDATORY`) los usa «Editar perfil» para bloquear un nombre sin reservarlo. Las caducadas las purga una tarea programada (`service/UsernameReservationCleanupConfig`, `streambox.username-reservations.cleanup.*`, desactivada en el perfil `test`).
- **Para Supabase:** solo crea dos tablas vacías; el callback de Flyway las cierra a la API pública. Las reservas que hubiera en memoria se pierden al desplegar, como en cualquier reinicio anterior.
- **Tests:** `FlywaySchemaIntegrationTest` y `PostgresSchemaIntegrationTest` (columnas, claves, cascada, sin FK a `users`, índice, `CHECK`), `UsernameReservationRepositoryIntegrationTest` (H2) y `PostgresUsernameReservationIntegrationTest` (los mismos casos, `UsernameReservationQueryContract`, más 4 de concurrencia real).

#### V14: `user_movie_progress` y `user_episode_progress` (progreso de visionado)

`V14__watch_progress.sql` (SQL portable) guarda **por dónde va cada usuario** en cada película o episodio, para «Reanudar» y para la fila «Seguir viendo» (capítulo 15 ter):

- **Una fila por (usuario, título) que se sobrescribe** en cada guardado: no es un historial, es «el último punto conocido». Columnas: `position_seconds`, `duration_seconds` (la duración **del vídeo reproducido**, que es la que conoce el reproductor; no se deduce de `movies.duration`, que va en minutos y la escribe el administrador a mano) y `updated_at` (la pone la aplicación con su `Clock`, sin `DEFAULT`).
- **Dos tablas y no una con dos claves ajenas opcionales**, como los «me gusta» de la V8: cada fila tiene una sola clave ajena obligatoria con su cascada, y la unicidad puede ser la clave primaria (con columnas opcionales harían falta índices únicos parciales, que H2 no tiene).
- **Restricciones en la base de datos:** `0 ≤ position_seconds ≤ duration_seconds` y `1 ≤ duration_seconds ≤ 86400` (24 h; evita, por ejemplo, un cliente que mande milisegundos). «Terminado» (≥ 95 %) **no** es una restricción: es una regla de la aplicación (`WatchProgress.FINISHED_PERCENT`).
- **`ON DELETE CASCADE`** en las cuatro claves ajenas: borrar un usuario, una película, un episodio o una serie (que borra sus episodios) se lleva el progreso.
- **Índices:** la clave primaria empieza por `user_id`; `idx_*_progress_movie_id`/`episode_id` para que la cascada al borrar un título no lea la tabla entera, y `idx_*_progress_user_updated_at` (`user_id, updated_at DESC`) para «Seguir viendo».
- **El *upsert* no es `ON CONFLICT DO UPDATE`**, porque H2 no lo admite ni en modo PostgreSQL, y `MERGE` puede fallar con dos guardados simultáneos en PostgreSQL. `WatchProgressRepository` hace `UPDATE` y, si no tocó ninguna fila, `INSERT … ON CONFLICT DO NOTHING`; si ese `INSERT` tampoco insertó (otro guardado se le adelantó), repite el `UPDATE` (hasta 3 intentos).
- **Para Supabase:** solo crea dos tablas vacías; el callback de Flyway las cierra a la API pública.
- **Tests:** `FlywaySchemaIntegrationTest`, `PostgresSchemaIntegrationTest`, `PostgresBaselineAdoptionIntegrationTest` (los cuatro índices nuevos), `WatchProgressRepositoryIntegrationTest` (H2) y `PostgresWatchProgressIntegrationTest`, que comparten los casos de `WatchProgressQueryContract`.

#### V15: subtítulos (`subtitles_url`) y «visto» que no se pierde (`finished_at`)

`V15__subtitles_and_finished_at.sql` (SQL portable) hace dos cosas independientes:

- **`movies.subtitles_url` y `episodes.subtitles_url`** (`VARCHAR(500)`, opcionales): la URL de un archivo WebVTT para el reproductor (§15 ter.5). Dos `CHECK` por tabla como defensa en profundidad: empieza por `https://` (y tiene algo detrás) y **no hay subtítulos sin vídeo** (`subtitles_url IS NULL OR video_url IS NOT NULL`). Que sea un `.vtt` lo comprueba la API (`@WebVttUrl`): en SQL no hay una forma portable y legible de hacerlo.
- **`user_movie_progress.finished_at` y `user_episode_progress.finished_at`** (`TIMESTAMP WITH TIME ZONE`, nulas): el instante en que el usuario **terminó el título por primera vez** (≥ 95 %). Antes solo se guardaba el último punto, así que volver a ver algo terminado y parar en el minuto 2 lo «desmarcaba». Ahora el *upsert* pone `finished_at` al guardar una posición terminada si era nula y **no lo toca** al guardar una menor; solo desaparece si se borra la fila («Quitar de Seguir viendo»).
  - **Relleno:** las filas ya terminadas por posición reciben `finished_at = updated_at`. Lo que ya se había desmarcado antes de la V15 no se puede recuperar (no quedó rastro).
  - **`CHECK`:** `finished_at <= updated_at`, y **«terminado implica visto»** (`ck_*_progress_finished_has_finished_at`: `finished_at IS NOT NULL OR position*100 < duration*95`). Este último lo propuso `database`: la base de datos garantiza que nunca hay una fila terminada sin `finished_at`. **Coste:** una versión anterior de la aplicación (que no conoce `finished_at`) ya no podría guardar una posición terminada; antes de volver atrás habría que quitar esos dos `CHECK`.
  - **Carreras:** si dos guardados se cruzan y confirma el último el de instante más antiguo, el `UPDATE` recorta `finished_at` a `updated_at` (`CASE WHEN finished_at > :updatedAt THEN :updatedAt …`) en lugar de chocar con el `CHECK`; el título sigue visto. Probado en H2 y con una carrera real en PostgreSQL.
- **Sin índices nuevos:** el historial y las cifras leen las filas de un usuario por la clave primaria o por `idx_*_user_updated_at`; un índice más costaría en cada guardado del reproductor sin que ninguna consulta lo use.
- **Para Supabase:** no borra nada; solo rellena `finished_at` en las filas terminadas, en una transacción, y añade los `CHECK` después del relleno.
- **Tests:** `FlywaySchemaIntegrationTest` y `PostgresSchemaIntegrationTest` (sección V15), `WatchedAtMigrationH2Test` y `PostgresWatchedAtMigrationIntegrationTest` (el relleno, con el mismo escenario `WatchedAtMigrationScenario`), `WatchProgressTest` y los casos nuevos de `WatchProgressQueryContract` (H2 y PostgreSQL).

#### V16: imagen horizontal del banner (`backdrop_url`) e imagen del episodio (`episodes.image_url`)

`V16__backdrop_and_episode_image.sql` (SQL portable) añade tres columnas `VARCHAR(500)` opcionales y **sin relleno**: las filas existentes quedan a `NULL` y se ven como antes.

- **`movies.backdrop_url` y `series.backdrop_url`**: una imagen **horizontal** (16:9; se recomienda de al menos 1280 px) para el banner del inicio y de la página del título. El póster (`image_url`, vertical y de unos 600 px) ampliado como banner se veía borroso a 1280 px o más (ver «Imagen de fondo» en el cap. 20).
- **`episodes.image_url`**: la imagen propia del episodio (miniatura de la lista de episodios y `poster` del reproductor). Sin ella se usa la de la serie, como antes.
- **`CHECK`** (`ck_movies_backdrop_url`, `ck_series_backdrop_url`, `ck_episodes_image_url`): nula, o empieza por `https://` o por `/covers/` con algo detrás. Se compara el prefijo con `SUBSTRING(… FROM 1 FOR 8)` y no con `LIKE`, porque en `LIKE` `_` y `%` son comodines y el carácter de escape cambia entre motores. El nombre del archivo de `/covers/` solo lo valida la API (`@HttpsUrl(allowLocalCovers = true)`).
- **API:** `backdropUrl` en `MovieRequest`/`MovieResponse` y en `SeriesRequest`/`SeriesResponse`/`SeriesDetailResponse` (y, por tanto, también en búsquedas, recomendaciones, favoritos y «me gusta», que usan esas mismas respuestas); `imageUrl` en `EpisodeRequest`/`EpisodeResponse` (también dentro de `seasons[].episodes[]`).
  - En blanco = `null` (`blankToNull` en los mappers: un texto en blanco violaría el `CHECK` y daría un 500); en un `PUT`, omitirlo lo borra.
  - Mensajes (contrato con el frontend): «La URL de la imagen de fondo debe empezar por https:// o ser una portada propia (/covers/archivo)» y «… no puede superar los 500 caracteres» (`MovieRequest.BACKDROP_URL_*`, también para series), y los mismos «… de la imagen del episodio …» (`EpisodeRequest.IMAGE_URL_*`). La longitud se comprueba antes que el formato, como en la portada.
  - Catálogo de casos común con el frontend en `frontend/src/test/imageUrlCases.json`, que leen `ImageUrlParityContractTest` (los cinco campos de imagen) y `lib/imageUrl.parity.test.ts`.
- **Vuelta atrás:** una versión anterior de la aplicación arranca (Hibernate no valida columnas que no conoce) y simplemente no ve las imágenes.
- **Para Supabase:** no hay tablas nuevas; solo tres columnas nulas y sus `CHECK`.
- **Tests:** la sección V16 de `FlywaySchemaIntegrationTest`, `PostgresSchemaIntegrationTest` y `PostgresSeriesSchemaIntegrationTest`; `BackdropAndEpisodeImageIntegrationTest` (alta, edición, borrado con un `PUT` sin el campo, errores en el campo correcto y OpenAPI); `ImageUrlParityContractTest`; y el contrato del catálogo de demostración (`DemoCatalogScriptContract`, que también rellena el fondo de las películas de demostración creadas antes de la V16).

#### V17: valoraciones de 1 a 5 estrellas (`user_movie_ratings`, `user_series_ratings`)

`V17__user_ratings.sql` (SQL portable) crea dos tablas vacías, una por tipo de título, como los «me gusta» de la V8: así cada fila tiene una clave foránea de verdad hacia su título. Uso en §14.10.

- **Columnas:** `user_id`, `movie_id`/`series_id`, `rating SMALLINT NOT NULL`, `created_at` y `updated_at` (`TIMESTAMP WITH TIME ZONE NOT NULL`, **sin `DEFAULT`**: los escribe la aplicación con su `Clock`, como en la V8 y la V14).
- **Restricciones:** PK `(user_id, <título>_id)` (un voto por usuario y título), FKs `ON DELETE CASCADE` a `users` y al título (`fk_movie_ratings_user`, `fk_movie_ratings_movie`, `fk_series_ratings_user`, `fk_series_ratings_series`; el servicio usa esos nombres para traducir una carrera con un borrado), `CHECK (rating BETWEEN 1 AND 5)` y `CHECK (created_at <= updated_at)`.
- **Índices:** `idx_movie_ratings_movie_rating (movie_id, rating)` y su gemelo de series. La PK empieza por `user_id` y no sirve para buscar por título; este índice sirve para la cascada al borrar el título y para el resumen (`COUNT(*)` y `SUM(rating)` de un título: en PostgreSQL basta con leer el índice). No hay índice `(user_id, updated_at)`: llegará con una sección «Tus valoraciones» del perfil, si se hace, junto con su consulta.
- **Acceso:** `repository/RatingRepository` con `JdbcClient`, sin entidad (como `WatchProgressRepository`). *Upsert* = `UPDATE` y, si no tocó filas, `INSERT … ON CONFLICT DO NOTHING` y vuelta al `UPDATE` si otra petición lo insertó a la vez (como mucho tres vueltas; H2 no admite `DO UPDATE`). El `UPDATE` hace `updated_at = CASE WHEN created_at > :at THEN created_at ELSE :at END`, para que dos pestañas cruzadas o un reloj que retrocede nunca rompan el `CHECK` de fechas. **El resumen no usa `AVG`**: en H2, `AVG` de un `SMALLINT` trunca a entero (4 y 5 darían 4); devuelve `RatingSummary(count, sum)` y la media la calcula el servicio. Tabla y columna salen de un `enum` privado con constantes; ids y nota van siempre como parámetros.
- **Para Supabase:** solo crea tablas nuevas y vacías; el *callback* de Flyway las cierra a la API pública solo. Una versión anterior de la aplicación sigue arrancando (no las conoce).
- **Tests:** la sección V17 de `FlywaySchemaIntegrationTest` y `PostgresSchemaIntegrationTest`, la adopción de una base heredada en `PostgresBaselineAdoptionIntegrationTest`, `RatingQueryContract` (los mismos casos en H2 con `RatingRepositoryIntegrationTest` y en PostgreSQL) y `PostgresRatingIntegrationTest` (carreras reales: la inserción simultánea acaba en una fila y un solo «nueva», y 16 usuarios votando a la vez dan un resumen exacto).

### 5.5 SQL portable

Los tests usan **H2** (una base de datos en memoria) en «modo PostgreSQL», así que las migraciones tienen que funcionar en los dos motores. Por eso se usa SQL estándar (`GENERATED BY DEFAULT AS IDENTITY`, `ALTER COLUMN ... SET DATA TYPE`). Si algún día hace falta algo exclusivo de PostgreSQL (índices `pg_trgm`, `unaccent`), solo se podrá probar con los tests de Testcontainers (capítulo 22).

---

## 6. Entidades JPA

Las entidades (`…/entity`) son clases Java que representan filas de una tabla. JPA (la especificación) e Hibernate (la implementación) se encargan de convertir entre objetos y filas.

### 6.1 Anotaciones principales (con `Movie` como ejemplo)

```java
@Entity                       // es una entidad: Hibernate la gestiona
@Table(name = "movies")       // su tabla
@Getter @Setter               // Lombok genera getters y setters al compilar
public class Movie {

    @Id                                                    // clave primaria
    @GeneratedValue(strategy = GenerationType.IDENTITY)    // la genera la base de datos
    private Long id;

    @Column(nullable = false, length = 150)
    private String title;

    @CreationTimestamp                         // Hibernate la rellena al insertar
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @ManyToMany                                // relación muchos a muchos
    @JoinTable(name = "movie_genres",          // a través de esta tabla de unión
        joinColumns = @JoinColumn(name = "movie_id"),
        inverseJoinColumns = @JoinColumn(name = "genre_id"))
    private Set<Genre> genres = new HashSet<>();
}
```

- **`releaseYear` → `release_year`.** Hibernate convierte los nombres *camelCase* de Java en *snake_case* de SQL automáticamente.
- **`@Enumerated(EnumType.STRING)`** en `User.role` guarda el rol como texto (`'ADMIN'`), no como número. Si se guardara como número (0, 1) y alguien reordenara el `enum`, todos los roles cambiarían sin avisar.
- **`@ManyToMany` es `LAZY` por defecto**: los géneros no se cargan hasta que alguien los lee (capítulo 8).
- **`@DynamicUpdate` en `User`.** Por defecto Hibernate prepara un único `UPDATE` que reescribe **todas** las columnas con los valores que la entidad tenía en memoria. Si dos peticiones leen la misma fila sin bloquearla y cada una cambia una cosa, la que escribe la última devuelve a su valor antiguo lo de la otra (*actualización perdida*). Pasaba de verdad: un `PATCH /api/users/me` (avatar o nombre) que se cruzaba con un cambio de contraseña ya confirmado volvía a escribir el hash antiguo, y la contraseña antigua (quizá filtrada) volvía a valer. Con `@DynamicUpdate` el `UPDATE` solo lleva las columnas modificadas: el perfil nunca toca `password` y el cambio de contraseña nunca toca el perfil. No sustituye a un bloqueo cuando lo que se escribe **depende** de lo leído (por eso `PasswordChangeService` sigue bloqueando la fila, capítulo 10.4 bis). Coste: Hibernate genera el SQL en cada escritura en vez de reutilizar uno precalculado, irrelevante con lo poco que cambia una cuenta. Tests: `UserProfileUpdateIntegrationTest` (H2, en una sola transacción) y `PostgresIntegrityRaceTranslationQaIntegrationTest` (dos transacciones reales en PostgreSQL).

### 6.2 `Instant` y `@CreationTimestamp`

`Instant` es un momento absoluto en UTC («el 1 de octubre de 2026 a las 18:22:10 UTC»), sin ambigüedad de zona horaria. `LocalDateTime` (lo que se usaba antes) no lleva zona: «las 20:22» no significa nada sin saber dónde. Además, `hibernate.jdbc.time_zone=UTC` obliga a que Hibernate hable con la base de datos siempre en UTC.

`@CreationTimestamp` hace que Hibernate rellene la fecha justo antes del `INSERT`. Con `updatable = false`, nunca se sobrescribe.

### 6.3 `equals` y `hashCode` por id

Todas las entidades (`Movie`, `User`, `Genre`, `Series`, `Episode`) implementan la igualdad así:

```java
public boolean equals(Object other) {
    if (this == other) return true;
    return other instanceof Movie that && id != null && id.equals(that.getId());
}
public int hashCode() { return Movie.class.hashCode(); }   // constante
```

**Por qué así:**

- Dos objetos `Movie` que representan la **misma fila** deben ser iguales aunque se hayan cargado en momentos distintos. El `id` identifica la fila.
- Una entidad **aún no guardada** no tiene `id` (`null`) y solo es igual a sí misma.
- Se usa `that.getId()` (el getter) y no `that.id`, porque Hibernate a veces da un **proxy** (un objeto «falso» que carga los datos cuando se tocan) y el campo directo del proxy está vacío.
- **El `hashCode` es constante** porque el `id` cambia de `null` a un número al guardar. Si `hashCode` dependiera del `id`, una película metida en un `Set` antes de guardarla quedaría «perdida» dentro del `Set` después. Un `hashCode` constante es correcto (aunque menos eficiente para colecciones enormes, que aquí no hay).

### 6.4 Lombok

Lombok genera código al compilar a partir de anotaciones: `@Getter`/`@Setter` crean los getters y setters. Lo usan las entidades y dos DTOs antiguos (`CreateUserRequest`, `LoginRequest`). El resto de DTOs son `record`, que ya traen todo esto en el propio lenguaje.

---

## 7. Repositorios: cómo se generan las consultas

Los repositorios (`…/repository`) son **interfaces** que extienden `JpaRepository<Entidad, TipoDelId>`. Solo con eso ya tienes `findAll`, `findById`, `save`, `deleteById`, `existsById`, `count`… sin escribir nada.

Hay **cuatro formas** de añadir consultas, y el proyecto usa todas:

### 7.1 Consultas derivadas del nombre

```java
Optional<User> findByEmail(String email);
boolean existsByUsername(String username);
List<Movie> findAllByTitleIgnoreCase(String title);
```

Spring Data **lee el nombre del método** y genera la consulta: `findByEmail` → `select u from User u where u.email = ?`. `IgnoreCase` añade `upper(...)` a ambos lados. Si escribes un nombre que no corresponde a ningún campo, la aplicación no arranca.

### 7.2 JPQL con `@Query`

```java
@Query("select m from User u join u.favoriteMovies m where u.id = :userId order by m.title, m.id")
List<Movie> findFavoriteMovies(@Param("userId") Long userId);
```

JPQL se parece a SQL pero trabaja con **entidades y atributos Java** (`User`, `favoriteMovies`), no con tablas. Hibernate lo traduce a SQL.

### 7.3 SQL nativo con `@Query(nativeQuery = true)`

```java
@Modifying(flushAutomatically = true)
@Query(value = "INSERT INTO user_favorite_movies (user_id, movie_id) VALUES (:userId, :movieId)",
       nativeQuery = true)
void addFavorite(@Param("userId") Long userId, @Param("movieId") Long movieId);
```

SQL puro, tal cual se envía a la base de datos. Se usa para los favoritos porque es mucho más eficiente que la alternativa JPA (capítulo 15).

- **`@Modifying`** indica que la consulta modifica datos (no es un `select`).
- **`flushAutomatically = true`** hace que Hibernate envíe antes a la base de datos cualquier cambio pendiente en memoria, para que el SQL nativo vea el estado real.

### 7.4 `@EntityGraph`: cargar relaciones de golpe

```java
@Override
@EntityGraph(attributePaths = { "genres" })
Optional<Movie> findById(Long id);
```

Sobrescribe `findById` para que, al cargar **una** película, traiga sus géneros en la misma consulta (`JOIN`). Solo se hace aquí: en los listados paginados **no** se puede (capítulo 8).

### 7.5 `Specification`: filtros dinámicos

`MovieRepository` también extiende `JpaSpecificationExecutor<Movie>`, que añade `findAll(Specification, Pageable)`. Una `Specification` es un trozo de condición `WHERE` que se puede combinar con otros. Se usa para la búsqueda con filtros opcionales (capítulo 14).

---

## 8. Transacciones, carga diferida y el problema N+1

Este capítulo explica tres ideas que están muy relacionadas y que causan la mayoría de problemas de rendimiento y de errores raros con Hibernate.

### 8.1 Transacciones con `@Transactional`

Una transacción agrupa varias operaciones de base de datos para que se apliquen **todas o ninguna**. En Spring se pone `@Transactional` en el método del servicio:

```java
@Transactional                       // escritura: si algo falla, se deshace todo
public MovieResponse createMovie(MovieRequest request) { ... }

@Transactional(readOnly = true)      // lectura: más eficiente, Hibernate no vigila cambios
public Page<MovieResponse> getMovies(Pageable pageable) { ... }
```

Mientras dura la transacción, Hibernate mantiene abierta una **sesión** (el *contexto de persistencia*). Dentro de ella:

- Las entidades están «gestionadas»: si cambias un campo, Hibernate lo detecta y hace el `UPDATE` al confirmar. Por eso `MovieService.updateMovie` **no llama a `save()`**: basta con modificar la entidad.
- Si se lanza una excepción no controlada, la transacción se deshace (*rollback*).

### 8.2 Carga diferida (LAZY) y `open-in-view=false`

Los géneros de una película son `LAZY`: al cargar una `Movie`, Hibernate **no** carga sus géneros. Pone en su lugar una colección «vacía» que, la primera vez que la recorres, lanza la consulta.

Eso solo funciona **mientras la sesión está abierta**. Si intentas leer `movie.getGenres()` después de que termine la transacción, obtienes la temida `LazyInitializationException`.

Spring Boot, por defecto, tiene una opción (`open-in-view`) que mantiene la sesión abierta durante toda la petición HTTP, incluido el controlador y la serialización a JSON. Es cómodo pero peligroso: oculta consultas que se lanzan «sin querer» desde el controlador. En este proyecto está **desactivada**:

```properties
spring.jpa.open-in-view=false
```

**Consecuencia y regla del proyecto:** los servicios devuelven **DTOs, nunca entidades**, y el mapeo a DTO se hace **dentro** del método `@Transactional`. Así todo lo que hay que leer se lee mientras la sesión está abierta, y el controlador recibe un objeto «inerte» que no puede lanzar consultas.

### 8.3 El problema N+1 y la carga por lotes

Imagina una página de 20 películas. Al convertirlas a DTO se leen los géneros de cada una. Sin más configuración, Hibernate haría:

```
1 consulta  → las 20 películas
20 consultas → los géneros de la película 1, de la 2, ..., de la 20
```

Son **N+1** consultas (N = número de películas). Con 100 películas, 101 consultas. Es el problema de rendimiento más típico de los ORM.

**La solución obvia no sirve aquí.** Lo natural sería traer los géneros con un `JOIN FETCH`. Pero en una consulta **paginada** eso no funciona: el `JOIN` multiplica filas (una por cada género) y la base de datos no puede aplicar `LIMIT 20` sobre películas. Hibernate lo resuelve trayendo **todo el catálogo a memoria** y paginando en Java (y avisa con un *warning*). Con un catálogo grande, sería desastroso.

**La solución del proyecto: carga por lotes.**

```properties
spring.jpa.properties.hibernate.default_batch_fetch_size=50
```

Cuando Hibernate necesita los géneros de una película, aprovecha y carga los de **hasta 50 películas** de la sesión con una sola consulta `... where movie_id in (?, ?, ...)`. Resultado: **1 consulta para la página + 1 para el total + 1 para todos los géneros = 3**, da igual que la página tenga 5 o 100 películas.

`CatalogIntegrationTest` cuenta las consultas con las estadísticas de Hibernate y falla si el número crece con el número de películas. Así, si alguien rompe esto sin darse cuenta, un test lo detecta.

---

## 9. Seguridad (I): la cadena de filtros

Spring Security funciona con una **cadena de filtros**: cada petición pasa por una serie de objetos, uno tras otro, y cualquiera puede dejarla pasar, modificarla o cortarla y responder él mismo.

Toda la configuración está en `…/security/SecurityConfig.java`. Los filtros relevantes, en el orden en que actúan:

```
Petición ─► RateLimitingFilter ─► JwtAuthenticationFilter ─► (filtros de Spring) ─► Autorización ─► Controlador
              │ 429 si se pasa       │ identifica al usuario                          │ 401 / 403
```

### 9.1 Lo que configura `securityFilterChain`

| Configuración | Qué hace y por qué |
| :--- | :--- |
| `csrf.disable()` | CSRF es un ataque que aprovecha las **cookies** que el navegador envía solo. Como el token viaja en una cookie, el CSRF sí aplica: se desactiva el filtro de Spring porque la API es stateless y la defensa propia está en `JwtAuthenticationFilter` (sección 9.3, punto 5): cookie `SameSite=Strict` y cabecera obligatoria `X-Requested-With: StreamBox` en las peticiones no seguras autenticadas por cookie (con `Authorization: Bearer` no hace falta) |
| `SessionCreationPolicy.STATELESS` | No se crean sesiones HTTP (ni cookie `JSESSIONID`). Cada petición se autentica por sí misma con su token. El servidor no recuerda nada entre peticiones |
| `exceptionHandling(...)` | Sustituye las páginas de error HTML de Spring por respuestas JSON (capítulo 16) |
| `authorizeHttpRequests(...)` | Las reglas de acceso por ruta y método (ver abajo) |
| `addFilterBefore(...)` | Inserta nuestros dos filtros en la cadena, en el orden correcto |

### 9.2 Reglas de acceso

Se evalúan **de arriba abajo** y gana la primera que coincide:

| Método y ruta | Quién puede |
| :--- | :--- |
| `POST /api/users`, `POST /api/auth/login`, `POST /api/auth/refresh` | Cualquiera (registro, login y renovación de sesión; el refresh exige `X-Requested-With`, 10.4 bis) |
| `POST /api/auth/logout` | Cualquiera (público e idempotente: revoca la sesión del *refresh token* y borra las dos cookies), **siempre con `X-Requested-With: StreamBox`** (si no, 403 `CSRF_REJECTED`) |
| `POST /api/auth/email-verification`, `POST /api/auth/email-verification/resend` | Cualquiera (confirmar el correo y pedir otro enlace; solo `POST`, sin `X-Requested-With`, con límite por IP; capítulo 11). Las reglas se pusieron antes que los endpoints |
| `POST /api/auth/password-reset`, `POST /api/auth/password-reset/confirm` | Cualquiera («He olvidado mi contraseña»: pedir el enlace y confirmarlo con el token y la contraseña nueva; solo `POST`, sin `X-Requested-With`, con límite por IP; 10.5 y capítulo 11). También se pusieron antes que los endpoints |
| `/api/auth/logout-all`, `/api/users/me/password` (cualquier método) | Cualquier usuario autenticado (explícitas, antes de las demás de sus prefijos) |
| `/api/admin/**` (cualquier método) | Solo `ADMIN` (vistas de gestión, p. ej. series sin episodios) |
| `/api/users` con **cualquier método salvo `POST`** (el listado de cuentas; `GET`, `HEAD`, `PUT`...) | Solo `ADMIN` |
| `GET`, `HEAD /api/movies/**` | Cualquier usuario autenticado |
| `POST`, `PUT`, `PATCH`, `DELETE /api/movies/**` | Solo `ADMIN` |
| `GET`, `HEAD /api/genres/**` | Cualquier usuario autenticado |
| `POST`, `PUT`, `PATCH`, `DELETE /api/genres/**` | Solo `ADMIN` |
| `GET`, `HEAD /api/series/**` | Cualquier usuario autenticado |
| `POST`, `PUT`, `PATCH`, `DELETE /api/series/**` (incluye los episodios) | Solo `ADMIN` |
| **Cualquier otro método** sobre `/api/movies/**`, `/api/genres/**` y `/api/series/**` (regla de cierre del catálogo) | Solo `ADMIN` |
| `/actuator/health`, `/actuator/health/**` | Cualquiera (comprobaciones de salud) |
| `/v3/api-docs/**`, `/swagger-ui/**`, `/swagger-ui.html` | Cualquiera (en `prod` están desactivados) |
| **Todo lo demás** (`anyRequest()`) | Cualquier usuario autenticado |

**La regla de `/api/users` es por ruta, no por método** (auditoría de octubre de 2026). Antes decía solo «`GET /api/users` → `ADMIN`». Pero `HEAD /api/users` no coincidía con esa regla, caía en `anyRequest().authenticated()` y Spring MVC lo atendía con el `@GetMapping`: cualquier usuario normal ejecutaba el listado completo de cuentas y, como Tomcat envía `Content-Length` en el `HEAD`, deducía cuántas cuentas hay (125 bytes con 1 usuario, 387 con 3). Se reprodujo con una prueba contra el Tomcat real. **Lección: una regla de autorización atada a un método HTTP deja fuera a los demás; para recursos privilegiados, escribe la regla por ruta** (como ya se hace con `/api/admin/**`). La coincidencia es exacta: `/api/users/me` y `/api/users/me/**` no entran en ella y siguen siendo «autenticado».

La última regla es una red de seguridad: un endpoint nuevo que se olvide de añadir aquí queda **protegido por defecto**, no abierto. Por ejemplo, `/api/users/me` y `/api/users/me/favorites` caen en ella.

**Pero «autenticado» no basta para escribir.** Hasta octubre de 2026 solo había reglas para `GET` y `POST` de géneros, así que `PUT` y `DELETE` habrían caído en `anyRequest().authenticated()`: en cuanto se crearon esos endpoints, **cualquier usuario normal** habría podido editar o borrar géneros. Por eso se añadieron antes que los endpoints, y además una **regla de cierre del catálogo**: cualquier método que no sea lectura (`GET`/`HEAD`) sobre películas, géneros o series es solo para `ADMIN`. Así, un endpoint de escritura que se añada en el futuro nace protegido aunque se olvide su regla. `HEAD` va con `GET` porque es la misma lectura sin cuerpo (Spring MVC lo atiende con los `@GetMapping`). Lo vigilan `CatalogWriteAuthorizationIntegrationTest` (401/403 en cada método de escritura) y `CatalogClosureRuleRegressionIntegrationTest` (la regla de cierre no bloquea lecturas, endpoints personales, login/registro, Actuator ni Swagger; y un cambio de rol se aplica con el mismo token).

`hasRole("ADMIN")` comprueba que el usuario tiene la autoridad `ROLE_ADMIN`. El prefijo `ROLE_` lo añade el filtro JWT (sección 9.3).

### 9.3 `JwtAuthenticationFilter`: quién eres

Para cada petición:

1. Busca el token: primero la cabecera `Authorization: Bearer` (si existe, **manda ella**; un Bearer inválido da 401 aunque haya cookie válida) y, si no hay, la cookie `streambox_token`. Si no hay ninguna, **no hace nada** y deja pasar la petición (sin autenticar). Login, registro, refresh, logout, las dos rutas de la verificación del correo y las dos de «He olvidado mi contraseña» ignoran la cookie de acceso para que una vieja no los bloquee (ni pidan la cabecera CSRF sin tener sesión que proteger). Refresh y logout, además, exigen **siempre** `X-Requested-With: StreamBox` (también con Bearer): si no, 403 `CSRF_REJECTED` antes de tocar la base de datos.
2. Extrae el token y pide a `JwtService.parseAccessToken(token)` que lo valide y devuelva el email y la versión (`AccessTokenClaims`). Si el token está manipulado, caducado o lo emitió otro sistema, jjwt lanza una `JwtException` (o `IllegalArgumentException` si viene vacío): se registra en `DEBUG` **solo la clase** de la excepción y la petición sigue **sin autenticar**. No se registra el mensaje de jjwt, que puede repetir contenido del token que manda el cliente (p. ej. su `alg`), ni se usa `WARN`: cualquiera puede mandar tokens basura sin límite y llenaría el log; el 401 ya lo cuenta. Un token sin `subject` también es anónimo, y uno sin claim `ver` o con un `ver` que no sea un entero entre 0 y `Integer.MAX_VALUE` (texto, decimal, negativo...) también: `InvalidTokenVersionException` hereda de `JwtException`, así que nunca da 500.
3. **Busca el usuario en la base de datos** por email. Si no existe (por ejemplo, se borró la cuenta) **o tiene el correo pendiente de confirmar** **o su `token_version` ya no es la del claim `ver`** (`canUseSession(user, ver)`; la versión se compara con el mismo usuario que ya se lee, sin consulta extra; 10.4 bis; las cuentas `USER` anteriores a la `V9` quedaron así con sus sesiones abiertas, 10.4 bis), la petición sigue sin autenticar. Esta consulta está **fuera** del `try`: si la base de datos falla, el error **no** se confunde con «sin autenticar». Antes el filtro capturaba `Exception` y una caída de la BD daba 401 a un usuario con token válido, y el frontend le cerraba la sesión. Ahora la excepción sube, Tomcat la reenvía a `/error` y el cliente recibe **500 `INTERNAL_ERROR`** (sección 9.5); el frontend muestra el error con opción de reintentar y conserva la sesión (`JwtUserLookupFailureTomcatIntegrationTest`). Que jjwt solo lance esas dos excepciones ante cualquier token hostil lo vigila `JwtServiceTest` (43 tokens maliciosos): si una versión futura lanzara otra, ese test fallaría al actualizar la librería.
4. Crea un `AuthenticatedUser(id, email, role)` y lo guarda en el `SecurityContextHolder` con la autoridad `ROLE_<rol>`.
5. **Defensa CSRF.** Si la autenticación vino de la **cookie** y la petición no es segura (POST/PUT/PATCH/DELETE), exige la cabecera `X-Requested-With: StreamBox`; sin ella responde 403 `CSRF_REJECTED`. Una web ajena no puede poner esa cabecera sin un preflight CORS, y aquí no hay CORS abierto. Con Bearer no hace falta (no es una credencial que el navegador envíe solo).

**¿Por qué consulta la base de datos en cada petición, si el token ya lleva el email?** Porque así los cambios son **inmediatos**: si a un usuario le quitan el rol de administrador o le borran la cuenta, su token sigue siendo válido criptográficamente, pero a la siguiente petición el filtro lee el rol actualizado. Cuesta una consulta por petición (muy barata: busca por un campo `UNIQUE`, que tiene índice).

**¿Por qué `AuthenticatedUser` y no la entidad `User`?** La entidad lleva la contraseña cifrada y colecciones `LAZY`. Guardarla en el contexto de seguridad la expondría por todas partes y podría causar `LazyInitializationException`. `AuthenticatedUser` es un `record` pequeño con solo lo necesario.

**El filtro no rechaza nada.** Solo identifica. El rechazo (401/403) lo decide la etapa de autorización con las reglas de la sección 9.2.

### 9.4 401 frente a 403

| Código | Significa | Quién lo genera |
| :--- | :--- | :--- |
| **401** Unauthorized | «No sé quién eres»: sin token, token inválido o caducado, usuario borrado | `JwtAuthenticationEntryPoint` |
| **403** Forbidden | «Sé quién eres, pero no tienes permiso»: un `USER` intentando crear una película | `JwtAccessDeniedHandler` |

Ambos escriben el error con `SecurityErrorResponseWriter`. Hace falta una clase aparte porque estos componentes actúan **antes** de que la petición llegue a Spring MVC, así que `GlobalExceptionHandler` no puede capturarlos.

> **Detalle avanzado: `OncePerRequestFilter`.** Nuestros dos filtros se declaran como `@Bean` en `SecurityConfig`. Spring Boot registra automáticamente todo bean de tipo `Filter` también en el servidor web, así que en teoría podrían ejecutarse dos veces por petición. Heredar de `OncePerRequestFilter` lo impide: marca la petición la primera vez y se salta la segunda.

### 9.5 El reenvío a `/error` y el «401 falso»

Cuando algo llama a `response.sendError(...)` (o una excepción escapa de un filtro), Tomcat **reenvía la petición a `/error`** con otro tipo de despacho (`DispatcherType.ERROR`). En ese reenvío `JwtAuthenticationFilter` no vuelve a actuar (es `OncePerRequestFilter`), así que la petición llega **sin autenticar**. Antes, como `/error` no estaba permitida, cualquier error que tomara ese camino acababa en un **401 «Autenticación requerida» con `"path":"/error"`, aunque el token fuera válido**: el frontend lo trataba como sesión caducada. Casos reales encontrados (2026-10-08, tras la auditoría 2), todos con Tomcat real (MockMvc no hace el reenvío):

- **URL que rechaza el cortafuegos de Spring Security** (`StrictHttpFirewall`): `/api/genres;x=1`, `/api//genres`, `/api/genres/%2e%2e/x`, `/api/genres%25`. Ahora `security/JsonRequestRejectedHandler` (un bean `RequestRejectedHandler`, que Spring Security 7 recoge solo) responde directamente **400 `MALFORMED_REQUEST`** con el formato `ErrorResponse`, con un mensaje propio (el de la excepción describe la regla y la cadena maliciosa) y `X-Content-Type-Options: nosniff`, sin pasar por `sendError`. Registra el rechazo solo a DEBUG, para que un escáner no llene el log. Ojo: el cortafuegos comprueba algunas cabeceras **cuando alguien las lee**, no al entrar. Si la primera lectura ocurre ya dentro de Spring MVC (el `Content-Type` al leer el `@RequestBody`, p. ej. con un byte `0x85`), la excepción llega a `GlobalExceptionHandler` y no a ese manejador. Por eso `GlobalExceptionHandler` también trata `RequestRejectedException` (400 con el mismo mensaje y log a DEBUG); antes daba 500 y una traza a ERROR desde una ruta pública.
- **Errores con un `Accept` que no es JSON**: los resuelve `GlobalExceptionHandler` respondiendo siempre en JSON (capítulo 16).
- **Cualquier otro `sendError` o excepción en un filtro**: `SecurityConfig` permite el despacho de error (`dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()`, primera regla). **No abre la ruta `/error`**: un `GET /error` pedido por el cliente es un despacho `REQUEST` y sigue exigiendo autenticación (lo prueba `ErrorDispatchTomcatIntegrationTest`). La petición original ya pasó la autorización; el reenvío solo describe su error.

Al dejar pasar el despacho de error, lo que responde `/error` se ve de verdad. Lo responde **`exception/ApiErrorController`**, que sustituye al `BasicErrorController` de Spring Boot (basta con registrar un bean `ErrorController`: el de Boot lleva `@ConditionalOnMissingBean`). Su respuesta:

- siempre `ErrorResponse` en JSON, también con `Accept: text/html` (nada de la página «whitelabel»);
- el estado sale de `jakarta.servlet.error.status_code`, con la **misma tabla** estado → `code` que `GlobalExceptionHandler` (`exception/GenericHttpError`);
- mensajes genéricos (nunca el de `sendError` ni el de la excepción) y `path` con la ruta original, no `/error`;
- un `GET /error` pedido a mano con token responde 404, para que nadie pueda llenar el log de errores falsos.
- pone `X-Content-Type-Options: nosniff` (con `setHeader`, para no duplicarla): los errores que nacen en Tomcat antes de la seguridad, como un `TRACE` (405), no pasan por `HeaderWriterFilter`.

Como defensa extra, por si algún día vuelve a responder el controlador de Boot, `application.properties` fija `spring.web.error.include-*=never` en todos los perfiles (`ErrorDetailsNeverExposedPropertiesTest`), porque en `dev` `spring-boot-devtools` los pone a `always` y mostraría trazas. **Ojo, Spring Boot 4:** el prefijo es `spring.web.error`; el antiguo `server.error.include-*` ya no se aplica.

### 9.6 Por qué la API no tiene CORS (S12)

**CORS** es el mecanismo con el que un servidor le dice al navegador «deja que una web de *otro origen* lea mis respuestas». Aquí **no hay ninguna configuración de CORS, a propósito**: el navegador solo habla con el mismo origen (en desarrollo, el proxy de `/api` de Vite; en Docker, el de nginx), así que no hay nada que autorizar.

No es solo comodidad: **tres defensas cuentan con que no haya CORS.**

1. **La defensa CSRF** (`X-Requested-With: StreamBox` en las peticiones no seguras, 9.3). Una web ajena no puede poner esa cabecera sin un *preflight* (el `OPTIONS` con el que el navegador pregunta antes de enviar una petición «no simple») y, sin CORS, el servidor no se lo autoriza.
2. **El límite por IP** de login y registro (capítulo 11): `RateLimitingFilter` no cuenta las peticiones «simples» (las que no necesitan *preflight*) precisamente porque otra web podría enviarlas desde el navegador de la víctima.
3. **El límite de escrituras personales por usuario** (11.5): otra web no puede gastar el presupuesto de 60 por minuto de la víctima porque sus escrituras sin `X-Requested-With` se cortan con un 403 antes de llegar a `UserWriteRateLimitingFilter`. Es la defensa del punto 1, y con CORS abierto a un origen, ese origen sí podría enviar la cabecera.

Si alguien añadiera un `@CrossOrigin`, un `CorsConfigurationSource` o un `CorsFilter` «para que funcione el frontend», las tres defensas dejarían de proteger sin que fallara ningún otro test. Por eso `NoCorsIntegrationTest` (15 tests) falla si el contexto define alguno de esos beans, si un *preflight* de un origen ajeno a las rutas de auth, usuario y catálogo recibe alguna cabecera `Access-Control-*` (o prospera), o si una petición real con `Origin` ajeno (o `localhost`) la recibe. Se comprobó que los 15 fallan al añadir un `CorsConfigurationSource` que lo permite todo.

**Cuándo habría que abrir CORS y qué más habría que cambiar.** Solo si el frontend se sirviera desde *otro sitio* (otro dominio, no otro puerto del mismo): hoy no es el caso. Hacerlo no se arregla con una lista de orígenes: las cookies son `SameSite=Strict`, así que entre sitios distintos **ni siquiera viajarían**, y habría que revisar a la vez la defensa CSRF (un origen permitido puede poner `X-Requested-With`), el límite por IP, la cookie de dispositivo y la CSP de nginx. Dentro del mismo sitio (un subdominio hermano) sí viajarían, pero con el riesgo de *cookie tossing* que describe el plan. Esa decisión es de diseño, no de configuración: por eso el test obliga a tomarla conscientemente.

---

## 10. Seguridad (II): JWT, login y contraseñas

### 10.1 Qué es un JWT

Un JWT (*JSON Web Token*) es una cadena con tres partes separadas por puntos:

```
eyJhbGciOiJIUzI1NiJ9 . eyJpc3MiOiJzdHJlYW1ib3giLCJzdWIiOiJhbmFAbWFpbC5jb20iLC4uLn0 . Xk3...firma
      cabecera                               contenido (claims)                            firma
```

Las dos primeras son JSON codificado en Base64. **No están cifradas**: cualquiera puede leer el contenido. Por eso el token nunca lleva datos sensibles. El de StreamBox lleva:

```json
{ "iss": "streambox", "sub": "ana@mail.com", "iat": 1790000000, "exp": 1790086400 }
```

| Claim | Significado |
| :--- | :--- |
| `iss` (*issuer*) | Quién lo emitió: `streambox` |
| `sub` (*subject*) | De quién es: el email del usuario |
| `iat` (*issued at*) | Cuándo se emitió |
| `exp` (*expiration*) | Cuándo caduca: **15 minutos** después, por defecto (`jwt.access-token-ttl`). La sesión dura más gracias al *refresh token* (sección 10.4 bis) |
| `ver` (propio) | La `users.token_version` de la cuenta al emitirlo. Si después sube (cerrar sesión en todos los dispositivos, cambiar o restablecer la contraseña, confirmar el correo), el token deja de valer al momento (10.4 bis) |

La tercera parte es la **firma**: un HMAC-SHA256 de las otras dos partes calculado con el secreto `JWT_SECRET`, que solo conoce el servidor. Si alguien cambia una letra del contenido (por ejemplo, el email), la firma deja de coincidir y el token se rechaza. Sin el secreto es imposible fabricar una firma válida.

### 10.2 `JwtService`

- **Constructor**: construye la clave de firma **una sola vez** a partir de `JwtProperties` (ya validada: ≥32 caracteres = 256 bits, lo mínimo para HS256).
- **El algoritmo está fijado: HS256**, al firmar y al verificar (el analizador solo admite `HS256`). Antes lo elegía la librería según la longitud del secreto (`Keys.hmacShaKeyFor`: un secreto largo daba HS384 o HS512), y la documentación decía HS256. Un token con otro `alg` se rechaza (401).
- **`generateToken(user)` / `generateToken(user, tokenVersion)`**: crea el token con los claims de arriba y lo firma. Usa el `Clock` de la aplicación, así que los tests pueden adelantar el reloj para probar la caducidad. La variante de dos argumentos es la que hay que usar tras un incremento de la versión en la misma transacción (la entidad en memoria la tendría desfasada; 5.4, «V12»).
- **`parseAccessToken(token)`**: verifica la firma, la caducidad y que el emisor sea `streambox` (`requireIssuer`). Si todo es correcto, devuelve `AccessTokenClaims(email, tokenVersion)` (el `sub` y el `ver`). Si no, la librería (jjwt) lanza una excepción; un `ver` ausente o mal formado, `InvalidTokenVersionException` (también una `JwtException`).

### 10.3 Contraseñas con BCrypt

Las contraseñas **nunca se guardan en texto plano**. `SecurityConfig` declara un `BCryptPasswordEncoder`:

- **`encode("mi-contraseña")`** produce algo como `$2a$10$N9qo8uLOickgx2ZMRZoMye...`. El `10` es el **coste**: BCrypt repite su cálculo 2¹⁰ veces a propósito, para que probar contraseñas por fuerza bruta sea lento. Además incluye una **sal** aleatoria: la misma contraseña da un hash distinto cada vez, así que dos usuarios con la misma contraseña no tienen el mismo hash.
- **`matches(textoPlano, hash)`** comprueba si coinciden. No se puede «descifrar» el hash: solo se puede volver a calcular y comparar.

### 10.4 El login paso a paso

```mermaid
sequenceDiagram
    participant F as Frontend
    participant RL as RateLimitingFilter
    participant C as AuthController
    participant A as AuthenticationService
    participant L as LoginAttemptService
    participant DB as Base de datos

    F->>RL: POST /api/auth/login {email, password}
    RL->>RL: ¿esta IP superó 10 intentos/min?
    RL-->>F: 429 RATE_LIMIT_EXCEEDED + Retry-After (si se pasa)
    RL->>C: continúa
    C->>C: @Valid (email con formato, password no vacía y ≤1024)
    C->>A: login(email, password)
    A->>A: normaliza email (trim + minúsculas)
    A->>DB: findByEmail(email)
    A->>L: reserveAttempt(email)
    L-->>F: 429 ACCOUNT_LOCKED + Retry-After si la cuenta ya acumula 5 fallos en 15 min
    A->>A: BCrypt.matches(password, hash real o hash falso)
    alt incorrecto, o correcto pero la cuenta no ha confirmado su correo
        A->>L: recordFailure(intento) → intentos restantes
        A-->>F: 401 INVALID_CREDENTIALS + remainingAttempts (4, 3, 2, 1)
        L-->>F: o 429 ACCOUNT_LOCKED si este fallo era el 5.º
    else correcto y con el correo confirmado
        A->>L: recordSuccess(intento) (borra los fallos)
        A->>A: JwtService.generateToken(user)
        A-->>F: 204 + Set-Cookie streambox_token (JWT, 15 min, Path=/api)<br/>+ Set-Cookie streambox_refresh (sesión nueva, 7 días, Path=/api/auth)
    end
```

Detalles de seguridad que conviene saber defender:

1. **Normalizar el email.** El registro guarda el email en minúsculas y sin espacios. El login hace lo mismo; si no, registrarse con `Ana@Mail.com` impediría entrar escribiendo exactamente lo mismo.
2. **Mismo mensaje para todo.** Tanto si el email no existe como si la contraseña es incorrecta, la respuesta es la misma: «Email o contraseña incorrectos». Si fueran distintos, un atacante podría averiguar qué emails están registrados (*enumeración de usuarios*).
3. **El hash falso.** Si el email no existe, no hay hash con el que comparar, y la respuesta sería instantánea; si existe, BCrypt tarda ~100 ms. Esa diferencia de tiempo delataría qué emails existen. Por eso, cuando el usuario no existe, se compara contra un hash falso (`dummyPasswordHash`, calculado una vez en el constructor) para que el tiempo sea parecido.
4. **El bloqueo se comprueba antes que la contraseña.** Una cuenta bloqueada rechaza el login aunque la contraseña sea correcta; si no, el bloqueo no protegería nada.
5. **El intento se reserva antes de comprobar la contraseña** (`reserveAttempt`), de forma atómica. Si solo se contara al fallar, 20 peticiones simultáneas pasarían todas la comprobación de bloqueo mientras BCrypt trabaja y se probarían 20 contraseñas en vez de 5.
6. **Cuenta pendiente de confirmar el correo** (desde la `V9`; decisión del autor: las cuentas `USER` que ya existían también quedaron pendientes). **Con la contraseña correcta recibe exactamente lo mismo que con una incorrecta**: el 401 `INVALID_CREDENTIALS` con el mismo mensaje y los mismos `remainingAttempts`, sin cookies ni sesión. No es una rama aparte que imite el 401: `AuthenticationService.isUsableForLogin` (existe, contraseña correcta **y** correo confirmado) decide si se abre sesión, y todo lo demás sigue el mismo camino, `LoginAttemptService.recordFailure`.
   - **Por qué (incidencia QA-1, decisión del autor).** Antes respondía 403 `EMAIL_NOT_VERIFIED`, pensando que el aviso solo lo vería quien conoce la contraseña. Pero la contraseña de una cuenta pendiente **la puede haber elegido un atacante**: se registra con el email de la víctima y una contraseña suya (202, siempre igual) y luego intenta entrar con ella. Si el email era nuevo, el registro creó la cuenta pendiente con *su* contraseña y recibía 403; si ya tenía cuenta, no se creó nada y recibía 401. Dos peticiones bastaban para saber si un email estaba registrado, justo lo que el 202 del registro quería impedir. El aviso «confirma tu correo» solo tendría sentido si la contraseña la hubiera elegido el dueño del email.
   - **Es un fallo a todos los efectos:** gasta intento, bloquea la cuenta al 5.º (429 `ACCOUNT_LOCKED`), no borra los fallos anteriores y **no hace «conocida» la IP** (11.2). Una cuenta `USER` heredada puede tener IPs conocidas de antes de la `V9`: desde ellas gasta el contador de esa IP, exactamente como un fallo desde esa IP.
   - **Contrapartida aceptada:** quien acaba de registrarse e intenta entrar sin haber abierto el correo ve «Email o contraseña incorrectos» y, si insiste, puede bloquear su propia cuenta 15 minutos. La pantalla de login le da la pista (revisar el correo de confirmación) y el botón «Reenviar el correo», que responde siempre 202 y solo envía si hay una cuenta pendiente (10.5).
   - Tests: `EmailVerificationSecurityIntegrationTest` (mismo cuerpo que un fallo, bloqueo, IP conocida de una heredada, sin cookies), `AuthenticationServiceTest` (se cierra con `recordFailure`, nunca con `recordSuccess`) y el oráculo completo en `EmailVerificationQaIntegrationTest.entrarConLaContrasenaDelRegistroNoRevelaSiElEmailYaTeniaCuenta`.
7. **La contraseña del login no tiene mínimo** (las cuentas antiguas de 8 caracteres siguen entrando: la política de 12 solo se aplica al registrarse), pero sí un **máximo de 1024 caracteres**, para no leer cuerpos enormes ni pasárselos a BCrypt. Ese 400 ocurre antes del servicio, así que no gasta intento de la cuenta.

### 10.4 bis La sesión renovable (*refresh token*)

**El problema.** Un JWT es *stateless*: el servidor no guarda nada, así que no puede «anularlo». Con un token de 24 horas, uno robado valía 24 horas, y cerrar sesión solo borraba la cookie del navegador. La solución estándar son **dos tokens**:

| | Token de acceso (`streambox_token`) | *Refresh token* (`streambox_refresh`) |
| :--- | :--- | :--- |
| Qué es | JWT firmado (sección 10.1) | 32 bytes aleatorios en base64url (43 caracteres), **sin significado** |
| Vida | 15 minutos | 7 días, y la sesión entera como mucho 30 desde el login |
| Dónde se guarda en el servidor | En ningún sitio | En `refresh_tokens`, **solo su SHA-256** (capítulo 5) |
| Cookie | HttpOnly, SameSite=Strict, `Path=/api` | HttpOnly, SameSite=Strict, **`Path=/api/auth`**: solo viaja a las rutas de `/api/auth` (login, refresh, logout, logout-all, verificación del correo y restablecimiento de la contraseña; solo refresh y logout la leen), nunca al resto de la API |
| Para qué | Cada petición a la API | Solo para pedir un token de acceso nuevo |

Así, un token de acceso robado vale como mucho 15 minutos, y cerrar sesión **sí** anula la sesión: el servidor revoca el *refresh token*. Se guarda solo el hash para que una copia de la base de datos no sirva para entrar (igual que con las contraseñas, aunque aquí basta SHA-256: el token es aleatorio y largo, no hace falta un hash lento como BCrypt).

**Las cookies se leen sin decodificar (`security/RequestCookies`).** `AuthController` no usa `@CookieValue`: Spring decodifica ese valor como si fuera parte de una URL, y con un `%` mal formado (`Cookie: streambox_refresh=%zz`, que Tomcat deja pasar porque es legal en una cookie) lanzaba una excepción y el endpoint respondía **500** (hallazgo QA-DC-1 de `qa`, noviembre de 2026; pasaba en login, refresh y logout). Ahora se leen con `request.getCookies()` tal cual: un valor raro es simplemente un token que no vale. `RateLimitingFilter` usa el mismo `RequestCookies.first`, así que el filtro y el controlador miran siempre **la misma** cookie. Con varias `streambox_refresh` se usa **solo la primera**, a propósito: probar varias, como hace el login con la cookie de dispositivo (11.2 bis), podría presentar un token ya rotado plantado por un subdominio hermano y disparar la detección de reutilización, que revoca la sesión entera de la víctima; además cada intento bloquea una fila y puede rotar tokens. Riesgo residual (bajo, exige controlar un subdominio): una cookie de refresh plantada delante haría que la renovación de la víctima falle y que su logout no revoque la sesión real en el servidor (sí borra sus cookies).

**`POST /api/auth/refresh`** (`AuthController` → `RefreshTokenService.refresh`), sin cuerpo:

1. Lee **solo** la cookie `streambox_refresh` (ignora la de acceso y `Authorization`). Exige `X-Requested-With: StreamBox` (403 `CSRF_REJECTED`); esas peticiones sin cabecera, que es lo único que puede mandar otra web, se rechazan antes de tocar la base de datos y **no** gastan el límite por IP (30 por minuto; aquí la regla de NV-A del capítulo 11 no sirve, porque el refresh no lleva cuerpo ni `Content-Type`).
2. Busca el hash con **bloqueo pesimista** (`findByTokenHashForUpdate`): si dos pestañas refrescan a la vez, la segunda espera a la primera.
3. Si el token está vigente, lo **rota**: crea un sucesor de la misma «familia» (la sesión), marca el viejo como revocado y lo enlaza con el sucesor, todo en la misma transacción. Responde **204** con las dos cookies nuevas.
4. Si llega un token **ya rotado**, alguien está usando una copia vieja: es la señal clásica de robo. Se **revoca toda la familia** (también el sucesor, que quizá tenga el ladrón) y responde 401. Es la *reuse detection* de OAuth 2.0. La transacción usa `noRollbackFor = SessionExpiredException` para que la revocación se guarde aunque la respuesta sea un error. **La revocación de la familia se hace en dos pasadas** (`revokeWholeFamily`), y no por descuido. En PostgreSQL (READ COMMITTED), si mientras se revoca otra petición está rotando el último token de la familia, el `UPDATE` espera a que esa rotación confirme y entonces vuelve a evaluar las filas que ya había elegido, pero **no ve el sucesor que se insertó después de empezar la sentencia**: quedaba vivo, justo el que podría tener un ladrón. La segunda pasada empieza ya con la rotación confirmada y lo revoca. Lo encontró la revisión de seguridad y lo prueban dos tests contra PostgreSQL real (una reutilización y un logout durante una rotación): sin la segunda pasada, queda un token activo.
5. **Gracia de 10 segundos:** si el token se rotó hace menos de 10 s y su sucesor sigue vivo, casi seguro son dos pestañas que refrescaron a la vez. Entonces se emite solo un token de acceso nuevo, sin rotar ni revocar (el navegador ya tiene la cookie del sucesor, que comparten todas las pestañas). Coste asumido: quien use un token robado en esos 10 s consigue un token de acceso de 15 minutos; su siguiente uso del token viejo ya revoca la sesión. **La versión de la cuenta se lee justo después de bloquear el token presentado y antes de mirar el sucesor**, y el JWT se firma con ella (en las dos ramas, gracia y rotación normal). Así, si «cerrar sesión en todos los dispositivos» confirma antes de mirar el sucesor, este sale revocado y no hay gracia; y si confirma después, el JWT lleva la versión vieja y el filtro lo rechaza. Con el orden contrario (sucesor primero, usuario después; en READ COMMITTED cada sentencia ve lo último confirmado) el intruso podía salir con un JWT de la versión **nueva**, válido 15 min (hallazgo BAJA-A de la revisión del 2026-11-08; `RefreshTokenServiceTest`, `RefreshGraceTokenVersionIntegrationTest` y su gemelo de PostgreSQL).
6. **Cuenta pendiente de confirmar el correo** (las cuentas `USER` que existían antes de la `V9` quedaron pendientes con sesiones abiertas): **401 `SESSION_EXPIRED`** y se revocan **todos** sus *refresh tokens* (en las dos pasadas de `revokeAllSessions`, pero **sin subir `token_version`**), no solo el presentado; también en la gracia del punto 5. La versión no hace falta aquí: el filtro ya rechaza cualquier JWT de una cuenta pendiente, y las dos únicas vías para quedar verificada (confirmar el correo y restablecer la contraseña) ya la suben. Subirla además creaba un interbloqueo (el refresh bloquea su token y después `users`; confirmar o restablecer, al revés: hallazgo BAJA-B). Queda un residual aceptado: con **varios** refresh vivos en una cuenta pendiente, confirmar el correo y un refresh simultáneo pueden cruzarse entre filas de `refresh_tokens` y PostgreSQL aborta uno (500, sin efecto de seguridad; el enlace se puede reintentar). Si no, la verificación se esquivaría renovando la cookie. Y se revocan todas porque una sesión abierta antes de demostrar el correo pudo abrirla quien se registró con un email ajeno: si después el titular real confirma el correo, esas sesiones no deben «despertar». Se comprueba después de las demás condiciones, para que la reutilización se siga detectando como siempre. **El filtro JWT hace lo mismo con el token de acceso:** como ya carga el usuario en cada petición, una cuenta pendiente se trata como anónima (401, igual que una cuenta borrada; `JwtAuthenticationFilter.canUseSession`). El frontend, ante ese 401, intenta renovar, recibe el 401 del refresh y vuelve al login, donde la pantalla le recuerda confirmar el correo y le ofrece reenviarlo (el login en sí responde el 401 de un fallo, 10.4 punto 6). Un 403 en el filtro lo dejaría dentro de la aplicación con todo fallando (un 403 no cierra la sesión).
7. En cualquier otro caso (sin cookie, desconocido, caducado, sesión de 30 días agotada, revocado por un logout, usuario borrado): **401 `SESSION_EXPIRED`**, el mismo cuerpo siempre (no se revela por qué), y las dos cookies se borran. El cliente no debe reintentar: va al login.

**Logout:** exige `X-Requested-With: StreamBox`; sin ella, 403 `CSRF_REJECTED` sin revocar nada ni borrar cookies. ¿Por qué, si es «solo» cerrar sesión? Un formulario de otra web no manda las cookies (SameSite=Strict), pero la respuesta de esa navegación sí traería los `Set-Cookie` que las borran: cualquier web podría cerrarte la sesión por fastidiar. Con la cabecera hace falta un *preflight* que, sin CORS, falla. Con ella, revoca la familia del *refresh token* de la cookie (si la hay) y borra las dos cookies; responde 204 aunque no haya sesión. Si la base de datos falla, responde 500 **sin** borrar las cookies, y el frontend avisa en vez de fingir que cerró (capítulo 19.2). Un token de acceso copiado sigue valiendo hasta su `exp` (≤15 min), pero ya no se puede renovar: el logout normal cierra **esta** sesión y no sube `token_version` (si lo hiciera, cerraría también las de los demás dispositivos). Para cortar también los JWT, «Cerrar sesión en todos los dispositivos».

**Cambiar la contraseña (`PUT /api/users/me/password`) y cerrar sesión en todos los dispositivos (`POST /api/auth/logout-all`).** Decisiones del autor: cambiar la contraseña cierra las **demás** sesiones y mantiene la actual; «todos los dispositivos» cierra **todas**, también la actual.

- **Cambio de contraseña** (`PasswordController` → `PasswordChangeService`): exige la contraseña actual (si no coincide, **400** `CURRENT_PASSWORD_INCORRECT`, no 401: la sesión es válida y un 401 haría que el frontend intentara renovar y te echara), aplica `PasswordPolicy` a la nueva y comprueba que sea distinta (solo después de verificar la actual, para no dar pistas). **Límites de intentos** por cuenta (`PasswordChangeAttemptService`): 5 fallos en 15 min → 429 (sin él, quien te robe la sesión podría adivinar tu contraseña actual por fuerza bruta), y 10 intentos en total en 15 min, sea cual sea el resultado, comprobado antes de cualquier BCrypt (contra el gasto de CPU con la contraseña correcta; ver 11.5). Esta ruta no cuenta en el límite general de escrituras personales. BCrypt se calcula **fuera** de la transacción, y al guardar se bloquea la fila del usuario y se comprueba que el hash no ha cambiado entre medias (dos cambios cruzados: el segundo recibe 400 en vez de pisar al primero). La otra escritura de la cuenta, editar el perfil, no bloquea (no decide nada a partir de la contraseña) y aun así no puede deshacer un cambio de contraseña: `User` lleva `@DynamicUpdate` y su `UPDATE` solo escribe el nombre y el avatar (capítulo 6.1).
- **Cómo se mantiene la sesión actual:** la cookie `streambox_refresh` tiene `Path=/api/auth`, así que el navegador **no la envía** a `/api/users/me/password` y el servidor no sabe cuál es «tu» sesión. Por eso revoca **todas** (`revokeAllSessions`, en dos pasadas por la misma carrera de READ COMMITTED que `revokeWholeFamily`) y abre una nueva para esta petición, en la misma transacción que guarda el hash: la respuesta (204) trae cookies nuevas, sigues dentro y una copia antigua de tu *refresh token* ya no sirve.
- **Logout en todos los dispositivos:** revoca todas las sesiones del usuario y borra las dos cookies; con la BD caída responde 500 sin borrarlas.
- **Ambos olvidan las «IPs conocidas» del login** (11.2): el cambio de contraseña conserva solo la IP de quien lo hace; el logout en todos los dispositivos no conserva ninguna.
- **Ambos anulan las cookies de dispositivo** (11.2 bis), porque suben `token_version`. El cambio de contraseña entrega una cookie nueva al navegador que lo hace; el logout en todos los dispositivos no entrega ninguna.
- **Revocación inmediata de los JWT de acceso (`token_version`, desde el 2026-11-08).** Antes, el token de acceso de los otros dispositivos seguía valiendo hasta 15 minutos. Ahora `RefreshTokenService.revokeAllSessions` sube primero `users.token_version` (5.4, «V12») y el filtro rechaza cualquier JWT cuyo `ver` ya no coincida: en la siguiente petición, 401, su refresh también falla (ya está revocado) y el frontend lleva al login. Se hace **en un único sitio** para que ningún flujo que «revoque todas las sesiones» pueda olvidarse del JWT: lo usan logout-all, el cambio y el restablecimiento de la contraseña y la confirmación del correo. **El cambio de contraseña emite el JWT de la sesión actual después** del incremento y con la versión leída de la base de datos (`findTokenVersionById`), no con la de la entidad bloqueada, que estaría desfasada: si no, el usuario se echaría a sí mismo. **No suben la versión:** el logout normal (solo esta sesión) y la reutilización de un refresh ya rotado (revoca solo esa familia; subirla cerraría todos los dispositivos del titular por el robo de una sesión). Coste: ninguno, porque el filtro ya leía el usuario en cada petición. **Riesgo aceptado (anterior a este cambio):** un login con la contraseña antigua que coincida (unos 100 ms, lo que tarda BCrypt) con un cambio de contraseña abre una sesión que sobrevive; cerrarlo exigiría bloquear la fila de `users` en cada login y no hay una respuesta honesta para el usuario legítimo (un logout-all simultáneo también lo dispararía). Se cierra con «todos los dispositivos». Documentado en `AuthenticationService.login`. Tests: `AccessTokenRevocationIntegrationTest` (cada flujo, por Bearer y por cookie, la sesión actual sigue tras cambiar la contraseña y cada `ver` no válido).

**Limpieza:** `RefreshTokenCleanupConfig` programa cada hora `deleteExpired`, que borra las sesiones caducadas y los tokens caducados hace más de 3 días. Se conservan unos días los rotados porque son los que delatan una reutilización. Se desactiva con `streambox.auth.refresh.cleanup.enabled=false` (así está en el perfil `test`).

**El frontend** (`lib/api.ts`) no ve nunca ninguno de los dos tokens. Si una petición recibe 401, pide un refresh (uno solo aunque fallen varias a la vez) y repite la petición una vez (capítulo 19.2).

**Cómo defenderlo en una entrevista:** «Tokens de acceso cortos y *stateless* para no consultar una lista de revocación en cada petición, más un *refresh token* opaco, guardado con hash, rotatorio y con detección de reutilización, para poder revocar sesiones. Las dos cookies son HttpOnly y SameSite=Strict, y la del refresh tiene un `Path` restringido para que no viaje con cada petición.»

Tests de la cuenta pendiente (login, filtro, refresh, rutas públicas de la verificación y sus límites): `EmailVerificationSecurityIntegrationTest`.

Tests: `RefreshTokenIntegrationTest` (30 casos: rotación, reutilización, gracia, caducidades, CSRF, límite, logout), concurrencia en H2 y contra PostgreSQL real (`PostgresRefreshTokenServiceConcurrencyIntegrationTest`: sin el bloqueo rotan todas), limpieza programada y validación de propiedades.

### 10.5 El registro

**El problema (auditoría de octubre de 2026, plan §2.9).** El registro respondía 409 «El correo electrónico ya está en uso», así que cualquiera podía averiguar si un email tenía cuenta; y como nadie comprobaba el correo, cualquiera podía registrarse con el email de otra persona y quedárselo. **La solución:** el registro responde **siempre lo mismo** y la cuenta no puede iniciar sesión hasta que su dueño abre un enlace que solo llega a su buzón.

`POST /api/users` → `UserController.createUser` → `RegistrationService.register` responde **202** con `{"message": "Si el correo es correcto, te llegará un enlace para confirmar tu cuenta."}` (`dto/AcceptedResponse`) en todos estos casos; lo que cambia es el **correo** que recibe el buzón:

| Caso | Qué hace |
| :--- | :--- |
| Email nuevo | Crea la cuenta **pendiente** (`users.email_verified_at` nula, rol siempre `USER`), un token y el correo «Confirma tu correo en StreamBox» con el enlace `<streambox.public-url>/verificar-email#token=<token>` (24 h, un solo uso) |
| Email de una cuenta confirmada | Correo «Ya tienes una cuenta en StreamBox» (con el enlace al login, sin token) y ningún cambio: la contraseña enviada se descarta |
| Email de una cuenta pendiente | Reenvía el enlace (con el límite silencioso por cuenta). Solo si la creó el registro con verificación y **todos** sus enlaces caducaron sin usarse (`EmailVerificationService.isReplaceable`) se **sustituye** por la nueva: quien la creó nunca demostró que el email fuera suyo. Una cuenta heredada (`USER` anterior a la `V9`, con sus favoritos) **nunca** se borra |
| Nombre de usuario ocupado | **409 `USER_ALREADY_EXISTS`**, como antes (el nombre no es secreto: se ve en la app), salvo que sea de una pendiente creada por el registro hace 24 h o más, que se borra y lo libera (**regla por nombre**, abajo). Depende **solo del nombre**, nunca del email: si respondiera distinto según el email enviado, se podría adivinar el email de cada nombre |
| Nombre **reservado** | El mismo 409. Cuando el email ya tenía cuenta (confirmada, pendiente o heredada) no se crea ninguna, pero el nombre enviado queda reservado lo mismo que si se hubiera creado (`service/UsernameReservations`, ver abajo) |

Detalles que importan:

- **El rol se fija a `USER`.** Nunca viene del cliente: `CreateUserRequest` ni siquiera tiene ese campo (si lo tuviera, cualquiera podría registrarse como administrador: *mass assignment*).
- **Mismo coste en todos los caminos.** La contraseña se cifra con BCrypt (~100 ms) **siempre**, antes de mirar la base, aunque el email exista y el hash no se use: si solo se cifrara al crear, el tiempo de respuesta delataría los emails registrados. Por lo mismo, el correo sale **después del commit y en otro hilo** (`email/EmailDispatcher`): la respuesta no espera al SMTP.
- **El oráculo del nombre y la reserva** (hallazgo M1 de la revisión de seguridad). Con un email nuevo, el registro crea una cuenta pendiente y su nombre `U` queda ocupado 24 h; con un email que ya tenía cuenta no se crea nada. Sin más, un segundo registro con `U` respondía **409** en el primer caso y **202** en el segundo: dos peticiones bastaban para saber si un email estaba registrado. Ahora, en los caminos que no crean cuenta (y también al perder la carrera por el email, ver «Concurrencia»), `U` queda **reservado** durante `streambox.email.verification-ttl` desde el primer intento (`UsernameReservations`, guardada en la base de datos desde la `V13`, ver 5.4), y el segundo registro da el mismo 409. La reserva **no estorba al dueño del email**: puede iniciar sesión y cambiarse el nombre a `U` en «Editar perfil»; cualquier otra cuenta que lo intente recibe el 409 (si no, sería el mismo oráculo con una cuenta propia). **La reserva vive en la base de datos** (pista NV-2 de la auditoría run-3): antes eran dos `SlidingWindowCounter` en memoria y se perdía al reiniciar el backend o al llenarse el tope `rate-limit.max-keys` (que un anónimo podía llenar con registros de relleno); entonces el segundo registro volvía a dar 202 frente a 409 y «Editar perfil» 200 frente a 409. Ahora la pendiente y la reserva viven en el mismo sitio y caducan igual. **La fila del nombre es además el cerrojo de cualquier asignación de nombre** (carrera que encontró la revisión de seguridad del arreglo): antes, una reserva aún sin confirmar era invisible para otra transacción, así que dos registros simultáneos (N, email con cuenta) y (N, email nuevo) podían dar 202 y 202, o un registro y un `PATCH /me` a N, 202 y 200, **solo** si el email tenía cuenta. Ahora el registro empieza **reservando** el nombre en todos sus caminos (también el de email nuevo: su pendiente reserva N 24 h con su email como dueño; si ya había una reserva vigente, 409) y «Editar perfil» empieza con `lockForRename(N)`; la otra transacción espera por la clave primaria hasta el commit. El cambio de nombre no deja reserva (si creó la fila, la borra antes del commit con `releaseRenameLock`). Efecto que hay que conocer: si una cuenta recién registrada se verifica y se cambia el nombre antes de 24 h, el anterior sigue reservado para los demás hasta entonces, igual que en el camino «el email ya tenía cuenta» (precisamente esa igualdad cierra el oráculo). **Sin interbloqueos:** cada transacción reclama un único nombre y siempre antes de bloquear filas de `users` (que después se bloquean en orden de id). Tests: `PostgresUsernameRaceIntegrationTest` (las dos carreras, en los dos órdenes, deterministas), `UsernameReservationRestartIntegrationTest` (un «arranque» con una instancia nueva del componente) y `UsernameReservationKeyLimitIntegrationTest` (tope de claves bajo). (Había otra limitación, que pedir otro enlace alargaba la vida del nombre de una pendiente nueva pero no la de una reserva: la cerró MEDIA-1, abajo.) Test: `RegistrationIntegrationTest.elSegundoRegistroConElMismoNombreRespondeIgualExistaONoElEmail` compara las dos secuencias.
- **Pasadas 24 h, «Editar perfil» también libera el nombre** (revisión de QA, QA-2). La reserva caduca a las 24 h, pero la pendiente creada con un email nuevo **no se borra sola** al caducar su enlace: sigue ocupando `U`. Si solo el registro la sustituyera, `PATCH /api/users/me` con `U` daría 409 en un caso (la pendiente sigue ahí) y 200 en el otro (la reserva ya caducó): el mismo oráculo, con una espera de 24 h que sirve para todos los emails probados a la vez. Por eso `UserService.updateProfile` aplica la **misma regla** que el registro (`EmailVerificationService.deleteIfUsernameReleased`: `releasesUsername` + `deleteIfEmailNotVerified`): si `U` lo tiene una pendiente que **ya no lo conserva** (siguiente punto), la borra y el cambio sale bien; si es confirmada, heredada o creada hace menos de 24 h, 409. Cuando el dueño del nombre está pendiente, bloquea las dos filas (la propia y la suya) **en orden de id**, como el registro, para no cruzarse en un interbloqueo con un registro sobre esas dos cuentas. Test: `EmailVerificationQaIntegrationTest.pasadas24HorasCambiarseElNombreAlDelRegistroRespondeIgual`.
- **Dos reglas: por email y por nombre** (incidencia MEDIA-1 de la revisión de seguridad de «He olvidado mi contraseña»). Antes, el nombre de una pendiente se liberaba con la misma regla que su email: «creada por el registro y **sin ningún enlace vigente**». El ataque: registrar (E, U) con un U aleatorio, esperar 24 h, pedir otro enlace para E (`/email-verification/resend` o `/password-reset`, que responden 202 a cualquiera) y, antes de que caduque, registrar U con otro email o ponérselo en «Editar perfil». Si E era nuevo, la pendiente (E, U) tenía un enlace recién emitido y U daba **409**; si E ya tenía cuenta, U solo estaba reservado 24 h y daba **202/200**: otro oráculo de emails registrados. Ahora hay dos reglas en `EmailVerificationService`:
  - **Por email** (`isReplaceable`, un registro **con el mismo email**): la de siempre. Solo se sustituye una pendiente creada por el registro y sin ningún enlace vigente, ni de verificación ni de restablecimiento (10.6): así nadie invalida el enlace que el titular tiene en el buzón registrándose otra vez con su email.
  - **Por nombre** (`releasesUsername`, otro registro con **otro** email o «Editar perfil»): una pendiente creada por el registro (la misma condición del primer token en la ventana del alta, así que una heredada **nunca**) deja libre su nombre cuando `createdAt + verification-ttl <= ahora`, **sin mirar los enlaces emitidos después**. El nombre dura exactamente lo mismo que la reserva y los dos caminos responden igual.
  - Si el nombre y el email son **de la misma cuenta** (se repite el registro con los dos), el nombre no da 409 pasadas las 24 h (con cualquier otro email ya estaría libre), pero no se borra por el nombre: decide la regla por email (con un enlace vigente, se conserva y solo se le reenvía el suyo).
  - **Coste asumido:** a quien se registró, no confirmó el correo en 24 h y pidió otro enlace (o uno de restablecimiento) le pueden quitar el nombre: quien lo pida borra su pendiente y el enlace deja de valer. No pierde datos (una pendiente nunca ha podido entrar) y puede volver a registrarse con su email, que queda libre. Tests: `EmailVerificationQaIntegrationTest.pedirOtroEnlacePasadas24HorasNoDelataElEmailAl{RegistrarseCon,CambiarseEl}Nombre` (reenvío y restablecimiento × cuenta confirmada, pendiente y heredada; mismo código y cuerpo sin `timestamp`), `PasswordResetIntegrationTest.repetirElRegistroConElMismoEmailYNombreNoBorraUnaPendienteConUnEnlaceVigente` y `...pasadas24HorasOtroEmailConElNombreBorraLaPendienteAunqueTengaUnEnlaceVigente` (el coste), y los unitarios de `EmailVerificationServiceTest` (límite exacto de 24 h).
- **Concurrencia.** Las filas implicadas (dueño del email y del nombre) se bloquean en orden de id con `UserRepository.findForUpdateById` (`@Lock(PESSIMISTIC_WRITE)`, a través de `EmailVerificationService.lockForUpdate`, que antes **desacopla** la entidad: si no, Hibernate devolvería la instancia ya cargada con el estado de antes del bloqueo). Si una fila **desaparece** mientras se espera su bloqueo (otro registro la sustituyó) o ya no tiene el nombre por el que se encontró, la decisión se repite con el estado nuevo **sin deshacer la transacción**: justo después de reclamar el nombre se toma un *savepoint* (`service/TransactionSavepoints`, JDBC sobre la conexión de la transacción, porque el `JpaTransactionManager` no admite `NESTED`) y se vuelve a él (`AccountsChangedException`, como mucho `MAX_ATTEMPTS = 4` intentos. Por qué 4: mientras el registro tiene el nombre, un atacante solo puede provocar tres cambios, cada uno una vez —que el dueño del nombre lo cambie o desaparezca, que se borre la pendiente del email y perder la carrera del `INSERT`—; con 3 intentos podía agotarlos y el 500 solo era posible si el email **no** tenía cuenta verificada, otro oráculo (BAJA-1 de la última revisión). Con 4, agotarlos solo pasa por un fallo, y entonces el 500 es legítimo). Así el nombre sigue bloqueado durante toda la decisión: antes, deshacer la transacción soltaba el cerrojo y un `PATCH /me` que esperaba detrás entraba **solo** si el email no tenía cuenta verificada (MEDIA-A de la revisión de seguridad del arreglo de NV-2). En PostgreSQL, volver al *savepoint* suelta los bloqueos de fila tomados después, así que cada intento vuelve a bloquear `users` en orden de id. Ningún correo ni contador en memoria se toca antes del último punto donde puede saltar la excepción. El primer enlace de una cuenta nueva se emite con la **misma fecha que la cuenta** (`issueForNewAccount(user, createdAt)`): `isPendingCreatedByRegistration` exige que el primer token llegue como mucho 5 min después del alta, y si se emitiera con la hora de después de las esperas, una espera larga haría pasar la cuenta por heredada. Antes se usaba `EntityManager.refresh(user, PESSIMISTIC_WRITE)`, que en ese caso lanza `EntityNotFoundException`: el registro (y el reenvío) acababan en **500** (hallazgo B2). Dos registros con el mismo nombre ya no llegan a chocar en `users`: el segundo espera por la fila de la reserva. Dos registros con el **mismo email nuevo** y nombres distintos: la cuenta se crea con `UserRepository.insertPendingUserIfAbsent` (`INSERT … ON CONFLICT DO NOTHING`, rol `USER` fijo; con un `saveAndFlush` de JPA, un fallo marcaría toda la transacción para deshacerla y el *savepoint* no la salvaría); si no inserta nada, el siguiente intento ve la cuenta del otro y sigue el camino «el email ya tiene cuenta» (el mismo 202, y su nombre queda reservado). **Mismo instante para la reserva y la cuenta** (BAJA-A): el registro toma `now` una sola vez (truncado a microsegundos, la precisión de PostgreSQL y H2) y lo usa como inicio de la reserva y como `created_at` de la pendiente, así que con email nuevo y con email registrado el nombre queda libre exactamente a la vez.

**Confirmar el correo** (`EmailVerificationController` → `EmailVerificationService`; rutas públicas, sin `X-Requested-With`, con su límite por IP del capítulo 11):

- **`POST /api/auth/email-verification`** `{"token": "..."}` → **204**. En una transacción consume el token con un único `UPDATE … WHERE used_at IS NULL AND expires_at > :now` (si dos peticiones llegan a la vez, solo una gana), marca la cuenta verificada, invalida sus demás enlaces y **revoca todas sus sesiones** (una cuenta heredada pudo iniciar sesión antes de la `V9`); tras el commit olvida sus «IPs conocidas». **No inicia sesión**: así el enlace, que viaja por correo, no se convierte en una forma de entrar. Inexistente, caducado, usado, invalidado o con otro formato (no son 43 caracteres Base64URL: ni se consulta la base) → **400 `INVALID_VERIFICATION_TOKEN`**, el mismo cuerpo en todos los casos.
- **`POST /api/auth/email-verification/resend`** `{"email": "..."}` → **202** siempre igual («Si hay una cuenta pendiente de confirmar con ese correo, te llegará un enlace nuevo.»); solo envía si la cuenta está pendiente. Email mal formado → 400 `VALIDATION_ERROR`. **Responde sin tocar la base de datos** (hallazgo B1): la petición solo normaliza el email y encola el trabajo en el ejecutor de correos (`EmailDispatcher.runInBackground`), que busca la cuenta, la bloquea, mira el límite, invalida los enlaces anteriores y guarda el nuevo en su propia transacción. Antes se hacía en la petición: un email sin cuenta costaba una consulta y uno pendiente unas seis, y esa diferencia de tiempo delataba qué emails tienen una cuenta pendiente. Se descartó un «suelo» de tiempo fijo: ocupa un hilo de Tomcat esperando, hay que elegirlo mayor que el peor caso (con la base lenta se supera y vuelve a notarse) y sigue usando una conexión por petición. Con `streambox.email.async=false` (los tests) el ejecutor corre en el mismo hilo y el correo ya está en la bandeja al responder. Si la cuenta desaparece mientras se espera su bloqueo, se trata como «sin cuenta».
- **Email sin caracteres de control** (hallazgo I1): `@Email` deja pasar los de `U+0080` a `U+009F` (p. ej. `U+0085`, «siguiente línea»), que acabarían en la base, en los logs y en la cabecera `To`. El email de `CreateUserRequest` y de `ResendVerificationRequest` lleva además `@Pattern(ControlCharacters.SINGLE_LINE_TEXT)` con el **mismo mensaje** que el formato («Debe tener un formato de correo electrónico válido»), así da igual cuál de los dos salte primero.
- **Tokens:** 32 bytes de `SecureRandom` en Base64URL sin relleno (43 caracteres); en `account_tokens` **solo su SHA-256** (capítulo 5.4, `V9`). Emitir uno invalida los anteriores, con la fila del usuario bloqueada.
- **Límite silencioso por cuenta** (`streambox.email.resend.*`): como mucho 3 correos por hora (el del registro cuenta) y uno por minuto. Pasado el límite se responde el mismo 202 sin enviar nada: un 429 por email revelaría que ese email tiene una cuenta pendiente. Se cuenta con los tokens de la base (sobrevive a reinicios); los avisos «ya tienes una cuenta», que no tienen token, con contadores en memoria.

El login de una cuenta pendiente responde, aunque la contraseña sea correcta, el mismo 401 `INVALID_CREDENTIALS` que un fallo y cuenta como intento fallido (capítulo 10.4, punto 6: si no, registrarse con un email ajeno y entrar con la contraseña elegida delataría si ese email ya tenía cuenta), y sus sesiones anteriores dejan de valer (10.4 bis). Los administradores de `AdminAccountInitializer` nacen verificados (12.2).

**Riesgo conocido: cuentas creadas con el email de otro** (*pre-account hijacking*, hallazgo M2). Cualquiera puede registrar el email de otra persona con una contraseña suya. La cuenta queda pendiente y no sirve, pero si la víctima pulsa el enlace del correo (que es legítimo) la verifica, y el atacante entra con su contraseña. Además, mientras el atacante pida reenvíos el enlace no caduca, y la víctima no puede registrarse con su email (su registro solo le reenvía el enlace de esa cuenta). **Mitigaciones:** el correo de verificación dice el **nombre de usuario** de la cuenta que se confirmaría («…poder iniciar sesión con la cuenta «pepe_92»…») y pide no abrir el enlace si no lo reconoce, pero sin dejarle en un callejón sin salida: le ofrece pedir en `<streambox.public-url>/recuperar-contrasena` un enlace para elegir su propia contraseña («al elegirla, la cuenta pasará a ser tuya y podrás cambiar el nombre en tu perfil»); y, desde la `V10`, **«He olvidado mi contraseña» cierra el riesgo** (sección 10.6): el dueño del buzón fija su propia contraseña sobre esa misma cuenta, que queda confirmada, con todas las sesiones cerradas y todos los enlaces anteriores (también los que pidió el atacante) invalidados. El correo «Ya tienes una cuenta» ya no dice «pide ayuda al administrador»: enlaza a `<streambox.public-url>/recuperar-contrasena`.

#### «He olvidado mi contraseña»: reglas de seguridad

Dos rutas públicas, `POST /api/auth/password-reset` (pedir el enlace, `{"email"}`) y `POST /api/auth/password-reset/confirm` (`{"token", "newPassword"}`). Como siempre, **las reglas se pusieron antes que los endpoints** (mientras no existan, responden 404 en vez de 401):

- **Públicas solo con `POST`** (`SecurityConfig`, rutas en `RateLimitingFilter.PASSWORD_RESET_PATH` y `PASSWORD_RESET_CONFIRM_PATH`): cualquier otro método, `/confirm/otra` o la barra final piden token (401). `/confirm` tiene su propia regla: no queda abierta por «colgar» de la otra ruta.
- **Límite por IP** (capítulo 11): 5 por hora al pedir el enlace (cada petición puede mandar un correo) y 20 cada 15 minutos al confirmar (el token tiene 256 bits: el límite es contra el abuso y deja margen para corregir una contraseña que no cumple la política). El límite **por cuenta** de los correos es del servicio y silencioso (202 siempre).
- **Sin `X-Requested-With` obligatorio**, como la verificación del correo. ¿Qué ganaría otra web enviándolas desde el navegador de la víctima (CSRF)? **Pedir el enlace:** nada; el email lo elige quien envía la petición (el atacante puede hacerlo él mismo) y el correo solo llega al buzón del titular, sin cambiar la contraseña ni cerrar sesiones. **Confirmar:** nada; fijar una contraseña elegida por el atacante exige el token, que solo está en el buzón de la víctima (en el fragmento `#token=`, que el navegador no envía a ningún servidor ni en el `Referer`), y con un token de su propia cuenta solo cambiaría su propia contraseña: la confirmación no inicia sesión ni toca las cookies, así que tampoco sirve para un «login CSRF». Además, sin CORS, otra web solo puede mandar `POST` «simples» (`text/plain`, formulario), que acaban en 415 y no gastan el límite.
- **La cookie de sesión se ignora** en las dos rutas (`JwtAuthenticationFilter.isCookieExempt`): quien tenga una sesión abierta en ese navegador no recibe un 403 CSRF, y la cuenta afectada la decide **solo el token**, nunca la sesión del navegador.
- **Al confirmar, la cuenta empieza de cero en el bloqueo:** tras el commit, `LoginAttemptService.forgetKnownIpsExcept(email, ip)` (olvida las «IPs conocidas» y deja como única la de quien confirma; por qué esa y no ninguna, en 10.6) y `LoginAttemptService.clearFailures(email)` (11.2). Sin lo segundo, el titular que se quedó fuera (por agotar sus intentos o porque alguien le bloquea la cuenta a propósito) seguiría recibiendo 429 `ACCOUNT_LOCKED` con la contraseña nueva hasta 15 minutos. La respuesta de la confirmación trae además una **cookie de dispositivo nueva** (11.2 bis) con la `token_version` ya subida; las anteriores dejan de valer.

Tests: `PasswordResetSecurityIntegrationTest` (válido con y sin endpoint: comprueba que la cadena de seguridad no responde 401/403/429), `RateLimitingFilterTest` y `LoginAttemptServiceKnownIpTest`.

#### El envío de correos (`email/`)

Los servicios no saben cómo sale un correo: piden a `EmailDispatcher` que lo envíe, y este llama a un `EmailSender` (interfaz) **después del commit** (si la transacción se deshace, nadie recibe un enlace a un token que no existe; si el SMTP falla, el alta no se deshace) y en su propio ejecutor (2 hilos, cola de 500: con el SMTP caído no acumula correos sin límite). Un fallo de envío deja un `WARN` con el asunto y el tipo de error, **nunca** el cuerpo (lleva el token) ni el destinatario. Los textos están en `AccountEmails`: solo texto plano y **un único dato que escribe el usuario, el nombre de la cuenta en el correo de verificación** (la mitigación del riesgo M2, arriba). Es un compromiso: quien se registra elige el nombre y podría usarlo para colar un texto («Llama al 600…») en un correo legítimo de StreamBox. Se acota así: como mucho 50 caracteres, siempre entre comillas «» y presentado como un nombre de usuario; en una sola línea (el registro convierte en espacios los controles y separadores, también `U+2028`/`U+2029`, y `AccountEmails.displayName` lo repite como segunda barrera; con un salto de línea se podría simular un párrafo); sin caracteres de formato invisibles (`\p{Cf}`, como `U+202E`, que invierte el texto), y en texto plano, sin HTML que inyectar. Es el nombre de la cuenta **que se verificaría**, no el del registro que provocó el correo (si la cuenta ya existía, son distintos). El aviso «Ya tienes una cuenta» no lleva nombre.

`EmailSenderConfig` elige el emisor de cada entorno:

| Perfil | Con `spring.mail.host` | Sin `spring.mail.host` (o vacío / en blanco) |
| :--- | :--- | :--- |
| `test` | `MemoryEmailSender` (bandeja en memoria) | igual |
| `e2e` | **el arranque falla** | `MemoryEmailSender`, solo con H2 en memoria (si no, el arranque falla) |
| `prod` | `SmtpEmailSender` | **el arranque falla** con un mensaje que explica qué variables faltan |
| `dev` (y otros) | `SmtpEmailSender` | `LoggingEmailSender` (escribe el correo en el log) |

- **Por qué `prod` no arranca sin SMTP:** en producción nadie lee la consola para copiar el enlace; los usuarios se registrarían y no podrían entrar nunca, sin ningún error visible, y el log tendría tokens válidos.
- **Un `spring.mail.host` vacío es «sin SMTP»** (revisión de QA, QA-3). Spring Boot solo mira si la propiedad existe y, con `SPRING_MAIL_HOST=`, crea un `JavaMailSender` sin servidor; antes `EmailSenderConfig` lo aceptaba, `prod` arrancaba y cada envío fallaba con un simple `WARN`: justo lo que la guarda quería evitar. Ahora decide con `StringUtils.hasText(spring.mail.host)`, igual que la guarda de `e2e` (y el backend del E2E pone `SPRING_MAIL_HOST: ''` en `frontend/playwright.config.ts`). Test: `EmailSenderConfigQaTest`.
- **Cómo ves el enlace en desarrollo** (`spring-boot:run` sin `SPRING_MAIL_HOST`): al arrancar sale un `WARN` «Sin servidor SMTP (spring.mail.host): los correos, con sus enlaces, se escriben en el log». Regístrate en `http://localhost:5173/registro` y busca en la consola del backend la línea `INFO` de `LoggingEmailSender` «Correo (sin SMTP configurado: solo se escribe en el log)», con `Para:`, `Asunto:` y el cuerpo: copia el enlace `http://localhost:5173/verificar-email#token=…` en el navegador y pulsa «Confirmar mi correo». Si prefieres una bandeja como la de Docker, arranca Mailpit en tu equipo y pon `SPRING_MAIL_HOST=localhost` y `SPRING_MAIL_PORT=1025`.
- **Con Docker**, el correo llega a Mailpit: `http://localhost:8025` (capítulo 4.6).
- **`test` y `e2e` usan siempre la bandeja**: los tests leen el enlace de ella. Con `test`, aunque haya SMTP (un `SPRING_MAIL_HOST` heredado de la terminal no debe mandar correos de verdad). Con `e2e`, un ADMIN la lee en **`GET /api/admin/e2e/emails?to=<email>`** (`E2eEmailInboxController`: `@Profile("e2e")`; bajo `/api/admin/**`, solo ADMIN; `@Hidden`, fuera del OpenAPI). Fuera de `e2e` la clase no existe, pero la regla de `/api/admin/**` va antes de buscar el controlador: un anónimo recibe 401, un USER 403 y solo un ADMIN ve el 404. Lo usan el E2E de Playwright y la colección de Postman (`docs/api/README.md`).
- **Guardas del perfil `e2e`** (`EmailSenderConfig.checkE2eEnvironment`, hallazgo I2). El arranque falla si `e2e` o `test` van junto con `prod`; y, desde la revisión, también si `e2e` va **sin** `prod` pero con señales de un despliegue real: un servidor SMTP (`spring.mail.host` con valor; vacío cuenta como no definido) o una base de datos que no es H2 en memoria (`spring.datasource.url` que no empieza por `jdbc:h2:mem:`). Antes, un `SPRING_PROFILES_ACTIVE=e2e` copiado por error a un despliegue arrancaba con la base real y dejaba a cualquier ADMIN leer los enlaces de todos. Con `e2e` siempre sale además un `WARN` al arrancar. El backend del E2E (`frontend/playwright.config.ts`: H2 en memoria, sin SMTP) cumple las dos condiciones.

#### Política de contraseñas (`security/password/PasswordPolicy`)

Solo se aplica a las **cuentas nuevas** (registro y creación del administrador inicial). Sigue la guía NIST SP 800-63B: **longitud y lista de bloqueo**, en lugar de reglas de composición del tipo «una mayúscula, un número y un símbolo», que producen contraseñas como `Password1!`, fáciles de adivinar y difíciles de recordar.

| Regla | Mensaje (en `validationErrors.password`) |
| :--- | :--- |
| Obligatoria | «La contraseña es obligatoria» |
| Entre **12 y 64 caracteres** | «La contraseña debe tener entre 12 y 64 caracteres» |
| Como máximo **72 bytes en UTF-8** | Mensaje propio (pide usar menos caracteres acentuados o especiales) |
| No es **común ni trivial**: una lista de ~200 contraseñas en el código (sin ficheros ni dependencias), comparada sin mayúsculas, y un mínimo de 5 caracteres distintos (`aaaaaaaaaaaa` no vale) | «La contraseña es demasiado común. Elige otra más difícil de adivinar.» |
| No contiene el **nombre de usuario** ni la **parte local del email** (si tienen 4 caracteres o más) | «La contraseña no puede contener tu nombre de usuario ni tu email.» |

- **¿Por qué 72 bytes?** BCrypt solo usa los primeros 72 bytes. Con la versión de Spring Security del proyecto, `BCryptPasswordEncoder` lanza una excepción si se pasan; antes se aceptaban hasta 100 caracteres, así que una contraseña de 64 caracteres con tildes (2 bytes cada una) acababa en un **500**. Era un bug real y ahora lo cubre un test.
- **Un solo mensaje por campo.** Hay prioridad: longitud > bytes > común > datos personales. Cada comprobación ignora lo que ya rechaza la anterior, porque el manejador de errores guarda un mensaje por campo y Bean Validation no garantiza el orden.
- **¿Por qué 4 caracteres en la regla de datos personales?** Con 3 había falsos positivos: la usuaria `ana` no podía usar «mañana iremos al cine».
- **Normalización para comparar.** Se quitan los caracteres invisibles de los extremos (separadores Unicode, controles y caracteres de formato, `\p{Z}`, `\p{Cc}` y `\p{Cf}`) con `validation/InvisibleEdges.strip` —el mismo recorte que usan `UserService` y `GenreService`— y se pasa a minúsculas. Con `trim()`, `password1234` rodeada de espacios de no separación pasaba la lista. La contraseña que se cifra es siempre la original.
- **Sin expresiones regulares en el recorte (ReDoS, pista NV-1 de la auditoría run-3).** Antes el recorte era la regex `^[…]+|[…]+$`: su segunda rama no tiene ancla inicial, y con una racha de *n* espacios seguida de una letra el motor la reintenta desde cada posición, **O(n²)**. La política recibe el nombre y el email **sin acotar**: `@ValidPassword` es una restricción de clase del grupo `Default` y Hibernate Validator la evalúa **aunque fallen** los `@Size` de esos campos (no hay `@GroupSequence` ni *fail fast*). Resultado medido: un `POST /api/users` anónimo con un nombre de 60.000 espacios ocupaba un hilo **56 s**. Ahora hay dos barreras: `InvisibleEdges.strip` recorre el texto una sola vez desde cada extremo (lineal; `InvisibleEdgesTest` comprueba que coincide con la regex antigua en todos los *code points* de Unicode) y `PasswordPolicy` no compara datos personales de más de `MAX_PERSONAL_DATA_INPUT_LENGTH` (320) caracteres, que de todas formas son inválidos por su `@Size`. Tests: `PasswordPolicyTest`, `CreateUserRequestValidationTest`, `UserServiceTest`, `GenreServiceTest` y `RegistrationPasswordPolicyIntegrationTest` (400 en tiempo acotado).
- Se implementa con una anotación de clase (`@ValidPassword` sobre `CreateUserRequest`, que implementa `NewPasswordRequest`), porque necesita ver a la vez la contraseña, el usuario y el email.
- El frontend solo valida la longitud (12–64); el resto lo decide el servidor y el formulario pinta su mensaje. Así la lista de contraseñas comunes no se duplica.

### 10.6 Recuperar la contraseña («He olvidado mi contraseña»)

**Qué resuelve.** Sin esto, quien olvidaba su contraseña perdía la cuenta, y el riesgo **M2** de 10.5 (registrar primero el email de otra persona con una contraseña propia) no tenía arreglo. Las reglas de seguridad de las dos rutas (públicas, límites por IP, sin `X-Requested-With`, cookie ignorada) están en 10.5, «“He olvidado mi contraseña”: reglas de seguridad», y en el capítulo 11; la interfaz, en 20.3 ter. Aquí, el flujo y sus decisiones.

`PasswordResetController` → `service/PasswordResetService`, con los tokens de `service/AccountTokens` (lo común con la verificación: emitir, formato, SHA-256 y límite silencioso):

1. **`POST /api/auth/password-reset`** `{"email"}` → **202** `{"message": "Si hay una cuenta con ese correo, te llegará un enlace para elegir una contraseña nueva."}` (`AcceptedResponse.PASSWORD_RESET`), **siempre igual y en el mismo tiempo**: la petición solo normaliza el email y encola el trabajo en el ejecutor de los correos (`EmailDispatcher.runInBackground`), como el reenvío de la verificación (10.5, hallazgo B1). En segundo plano, con la fila del usuario bloqueada: si el límite silencioso de la cuenta lo permite (3 por hora y uno por minuto, `streambox.email.resend.*`, contando **solo** los tokens de restablecimiento: pedir este enlace no gasta los reenvíos de la verificación ni al revés), invalida los enlaces de restablecimiento anteriores, emite uno nuevo (`PASSWORD_RESET`, `streambox.email.password-reset-ttl`, 1 h) y programa el correo «Restablece tu contraseña de StreamBox» con el nombre de la cuenta (y, por si es el caso M2, «Si no reconoces el nombre de usuario «X», puede que alguien registrara tu correo: al elegir la contraseña nueva, la cuenta pasa a ser tuya y podrás cambiar el nombre en tu perfil»: un nombre desconocido no debe hacerle descartar justo el enlace que le devuelve su email) y el enlace `<streambox.public-url>/restablecer-contrasena#token=<token>` (nunca de la cabecera `Host`; el token en el fragmento). Vale para **cualquier** cuenta: confirmada, pendiente, heredada o ADMIN. La pendiente también, a propósito: es justo la que un atacante pudo crear con el email de la víctima. Email mal formado → 400 `VALIDATION_ERROR` (depende solo del texto enviado).
2. **`POST /api/auth/password-reset/confirm`** `{"token", "newPassword"}` → **204** sin cuerpo y **sin cookies**. Token con otra forma (no son 43 caracteres Base64URL: ni se consulta la base), inexistente, caducado, usado o invalidado → **400 `INVALID_RESET_TOKEN`** («El enlace para restablecer la contraseña no es válido o ha caducado.»), el mismo cuerpo siempre.

**Por qué el token no se gasta con una contraseña que no vale.** El orden de `confirm` importa: (a) se busca el token vigente **sin consumirlo** y se aplica la `PasswordPolicy` contra el nombre y el email de **la cuenta del enlace** (que no vienen en la petición; por eso el DTO solo valida la longitud y el resto lo hace el servicio); si falla, 400 `VALIDATION_ERROR` en `validationErrors.newPassword` y el usuario corrige con el mismo enlace. Gastarlo le obligaría a pedir otro correo por una errata (y a esperar el minuto del límite). (b) El hash BCrypt (~100 ms) se calcula **fuera** de la transacción, para no tener una conexión del pool ocupada mientras tanto. (c) En la transacción, con la fila del usuario bloqueada (`findForUpdateById`), se repite la política (el nombre pudo cambiar en «Editar perfil» entre medias; sin BCrypt es barato) y solo entonces se consume el token con el `UPDATE … WHERE used_at IS NULL AND expires_at > :now` atómico. Dos confirmaciones con el mismo token (doble clic, dos pestañas) pasan la lectura inicial, pero la segunda espera al bloqueo y su `consume` devuelve 0: 400 y nada cambia (`PostgresPasswordResetConcurrencyIntegrationTest`, con hilos de verdad).

**Qué cambia al confirmar**, todo en esa transacción (si algo falla, nada cambia y el token sigue vigente):

- La contraseña (hash nuevo) y **el correo queda verificado** (`markEmailVerified`): quien tiene el token controla el buzón, la misma prueba que el enlace de verificación. **Esto es lo que cierra M2**: si la cuenta la creó un atacante con su contraseña, el dueño del buzón la sustituye por la suya y la cuenta pasa a ser de quien recibe los correos.
- **Todos** los tokens vigentes de la cuenta se invalidan, de los dos propósitos (`AccountTokenRepository.invalidateAllActiveTokens`): un enlace de verificación que pidió el atacante ya no sirve para nada.
- **Todas** las sesiones se revocan (`RefreshTokenService.revokeAllSessions`), y con ellas los JWT de acceso ya emitidos, que dejan de valer al momento (`token_version`, 10.4 bis), como en el cambio de contraseña del perfil.
- Tras el commit: `LoginAttemptService.forgetKnownIpsExcept(email, ip)` y `clearFailures(email)` (11.2). **Por qué se conserva la IP de quien confirma** (decisión del orquestador, la misma que en `PasswordChangeService`): olvidar todas expulsaría la IP conocida de un intruso que entró con la contraseña antigua, pero dejaría al titular sin ninguna, y cualquiera podría bloquearle la cuenta con 5 fallos antes de su primer login con la contraseña nueva. Quien confirma ha demostrado controlar el buzón, una prueba al menos tan fuerte como la contraseña (que es lo que hace «conocida» una IP en el login). Y los fallos se borran porque quien llega aquí suele venir de agotar sus intentos (o de que se los agoten): con la contraseña nueva debe poder entrar ya, no dentro de 15 minutos.
- **No inicia sesión**: el usuario entra después con la contraseña nueva. Así el enlace, que viaja por correo, no es una forma de entrar sin conocerla (y la confirmación no puede servir para un «login CSRF»: 10.5).

**El aviso «Tu contraseña de StreamBox ha cambiado».** Tras el commit sale un segundo correo (`AccountEmails.passwordChanged`) con la fecha (UTC), que se han cerrado las sesiones (en otros dispositivos «puede tardar unos minutos»: el JWT de acceso) y qué hacer si no fue él: proteger primero el correo (quien lo lea podría repetir el restablecimiento) y pedir otro enlace en `<public-url>/recuperar-contrasena`. Es la alarma del dueño si alguien con acceso a su correo le cambia la contraseña. No lleva token ni el nombre de la cuenta.

**Una pendiente con un restablecimiento vigente no es sustituible.** El registro sustituye una cuenta pendiente cuando todos sus enlaces de verificación caducaron (`EmailVerificationService.isReplaceable`, 10.5). Ahora mira también si tiene un `PASSWORD_RESET` vigente (decisión del orquestador): si no, un atacante podría registrar otra vez ese email justo después de que el titular pidiera el enlace, borrar la cuenta pendiente y, con ella, el token del correo que el titular está a punto de abrir. Esto vale para la **regla por email** (un registro con ese mismo email). Por el **nombre**, en cambio, una pendiente creada por el registro lo pierde a las 24 h de su alta aunque tenga un restablecimiento vigente (`releasesUsername`, 10.5, incidencia MEDIA-1): si no, pedir el enlace serviría para saber si un email tenía cuenta. Coste: si alguien pide su nombre, la pendiente se borra y el enlace deja de valer, pero el titular recupera su email libre y puede registrarse.

**Riesgos y límites conocidos.**

- **Quien controla el buzón controla la cuenta.** Es inherente a cualquier «He olvidado mi contraseña» por correo: por eso el enlace dura solo 1 hora, sirve una vez, pedir otro invalida el anterior y el aviso «ha cambiado» llega al buzón. No hay segundo factor.
- **También la del administrador.** La cuenta ADMIN se recupera igual, así que **quien controle el buzón de `ADMIN_EMAIL` puede ser administrador**: debe ser un correo del dueño de la instalación o uno que no pueda recibir correo (p. ej. `admin@streambox.local`), nunca uno de un dominio ajeno (lo advierten `.env.example` y el README). `AdminAccountInitializer` no cambia la contraseña de un ADMIN que ya existe (12.2): tras un restablecimiento, la que vale es la nueva aunque `ADMIN_PASSWORD` diga otra.
- **El token viaja en el fragmento** (`#token=`): el navegador no lo manda a ningún servidor ni en el `Referer`, pero queda en el historial hasta que la página lo quita de la URL (lo hace al cargar: 20.3 ter). Abrir el enlace no gasta nada (hay que escribir la contraseña), así que los antivirus que visitan los enlaces de los correos no pueden estropearlo.
- **El límite por cuenta es silencioso** y se cuenta con los tokens de la base (sobrevive a reinicios); un usuario que pide muchos seguidos no recibe más correos ni se entera (la página lo advierte: «usa el del correo más reciente»).
- **Los textos dicen «1 hora»** en la interfaz (`RESET_LINK_TTL_HOURS` de `frontend/src/lib/passwordReset.ts`) y en la descripción del OpenAPI de `PasswordResetController`; el correo lo calcula de la propiedad. Si se cambia `password-reset-ttl`, hay que cambiarlos a la vez (4.4; lo recuerdan un comentario en `application.properties` y el Javadoc de `EmailProperties`).

Tests: `PasswordResetIntegrationTest` (flujo completo con MockMvc), `PasswordResetServiceTest` y `AccountTokensTest` (unitarios), `PostgresPasswordResetConcurrencyIntegrationTest` (doble confirmación contra PostgreSQL real), `PasswordResetSecurityIntegrationTest` (reglas de seguridad), `AuthOpenApiDocumentationIntegrationTest` (documentación y `operationId`), la carpeta 11 de la colección de Postman (`docs/api/README.md`), el paso 6 de la prueba de humo de Docker en el CI (4.6) y, de punta a punta, `frontend/e2e/password-reset.spec.ts`.

---

## 11. Seguridad (III): rate limiting y bloqueo de cuentas

Hay dos protecciones contra la fuerza bruta, complementarias:

| Protección | Clase | Clave | Límite por defecto | Protege contra |
| :--- | :--- | :--- | :--- | :--- |
| **Por IP** | `RateLimitingFilter` | IP del cliente | Login: 10/min. Registro: 5/h. Refresh: 30/min (solo cuentan los que traen `X-Requested-With`; ver 10.4 bis). Confirmar el correo: 20 cada 15 min. Reenviar el correo: 5/h (ver «Verificación del correo», abajo). Pedir el enlace para restablecer la contraseña: 5/h. Confirmar el restablecimiento: 20 cada 15 min | Un atacante que prueba muchas cuentas desde una IP, o que usa el servidor para mandar correos |
| **Por cuenta** | `LoginAttemptService` | Email (con una cookie de dispositivo válida, email + dispositivo, ver 11.2 bis; para una «IP conocida», email + IP, ver 11.2) | 5 fallos en 15 min | Un atacante que prueba muchas contraseñas contra una cuenta desde muchas IPs |
| **Por usuario** (escrituras personales, 11.5) | `UserWriteRateLimitingFilter` | Id del usuario del token | 60 por minuto | Una cuenta (o una sesión robada) que machaca la base de datos con escrituras bajo `/api/users/me/**` |

Ambas responden **429 Too Many Requests** con la cabecera **`Retry-After`** (segundos que hay que esperar), que el frontend usa para la cuenta atrás. Se distinguen por el `code`: **`RATE_LIMIT_EXCEEDED`** (límite por IP) o **`ACCOUNT_LOCKED`** (cuenta bloqueada).

**Contrato del bloqueo por cuenta** (5 fallos en 15 minutos, configurable en `streambox.security.rate-limit.lockout.*`):

| Intento | Respuesta |
| :--- | :--- |
| Fallos 1.º a 4.º | 401 `INVALID_CREDENTIALS` «Email o contraseña incorrectos» con **`remainingAttempts`** = 4, 3, 2, 1 |
| 5.º fallo | 429 `ACCOUNT_LOCKED` + `Retry-After: 900` «Has superado el número máximo de intentos. La cuenta queda bloqueada durante 15 minutos.» |
| Cualquier intento durante el bloqueo (también con la contraseña correcta) desde una IP **desconocida** | 429 `ACCOUNT_LOCKED` con el tiempo que falta («…Inténtalo de nuevo en N minutos.») |
| Intento con una **cookie de dispositivo** válida para esa cuenta mientras otros la tienen bloqueada | Se procesa con normalidad; sus propios fallos tienen su contador de 5 en 15 min (ver 11.2 bis). Tiene prioridad sobre la IP conocida |
| Intento desde una **IP conocida** de esa cuenta mientras otros la tienen bloqueada | Se procesa con normalidad (contraseña correcta → 204 con `Set-Cookie`); sus propios fallos tienen su contador de 5 en 15 min (ver 11.2) |
| Login correcto | 204 con `Set-Cookie` (sesión y cookie de dispositivo); borra los fallos acumulados del contador contra el que se reservó y deja esa IP como «conocida» |
| Contraseña correcta de una cuenta **pendiente de confirmar el correo** | **Igual que un fallo**: 401 `INVALID_CREDENTIALS` con `remainingAttempts` (o el 429 del 5.º), sin cookies; gasta intento, no borra los fallos anteriores y no hace «conocida» la IP. Desde una IP ya conocida de la cuenta (heredada de antes de la `V9`) gasta el contador de esa IP, como cualquier fallo desde ella (10.4, punto 6) |

- `remainingAttempts` son los intentos que le quedan a la cuenta **con este fallo ya descontado**. Por eso nunca vale 0: el fallo que agota los intentos ya responde 429. En el resto de errores de la API el campo **no aparece** (ni siquiera como `null`).
- **No revela qué emails existen:** los números, los mensajes, las cabeceras y el bloqueo son idénticos para un email registrado y para uno inexistente (lo comprueba `LoginLockoutContractIntegrationTest`, que también mide que los tiempos de respuesta sean parecidos), y también para una cuenta pendiente con la contraseña correcta: si no, registrarse con un email ajeno y entrar con la contraseña elegida delataría si ese email ya tenía cuenta (incidencia QA-1).
- El frontend muestra «Te quedan N intentos antes de que la cuenta se bloquee 15 minutos» y, con `ACCOUNT_LOCKED`, un aviso de cuenta bloqueada con cuenta atrás en minutos y segundos (capítulo 20).

**Cómo reconoce el filtro las rutas.** `RateLimitingFilter` usa los mismos `PathPatternRequestMatcher` que las reglas de autorización, y las rutas (`LOGIN_PATH`, `REGISTER_PATH`, `REFRESH_PATH`, `EMAIL_VERIFICATION_PATH`, `EMAIL_VERIFICATION_RESEND_PATH`, `PASSWORD_RESET_PATH`, `PASSWORD_RESET_CONFIRM_PATH`) son constantes que `SecurityConfig` también usa en su `permitAll()`: lo público y lo limitado son siempre lo mismo. **Antes había un fallo de seguridad (encontrado por `qa` en octubre de 2026):** el filtro comparaba `request.getRequestURI()` con `equals`, pero ese método devuelve la ruta **sin decodificar**, mientras que Spring MVC decodifica cada segmento. `POST /api/auth/%6cogin` (la `l` codificada) llegaba al login sin pasar por el contador, y `POST /api/%75sers` creaba cuentas sin límite. El cortafuegos de Spring Security no lo impide, porque una letra codificada es legal. Lección: **para decidir sobre una ruta, compárala igual que la compara quien la enruta.**

**Qué peticiones gastan el límite por IP (según su `Content-Type`).** Login y registro no exigen la cabecera `X-Requested-With` y no hay CORS, así que una web ajena puede hacer que el navegador de la víctima les envíe `POST` «simples», los que no necesitan *preflight*: con `Content-Type` `text/plain`, `application/x-www-form-urlencoded` o `multipart/form-data` (la lista *CORS-safelisted* del estándar Fetch), o sin `Content-Type`. Spring las rechaza (415, o 400 sin cuerpo), pero **antes el filtro ya las había contado**: con unas pocas, la víctima quedaba en 429 sin poder entrar (pista NV-A de la auditoría 2, reproducida: tres `text/plain` → 415, y el login legítimo desde esa IP → 429). Ahora `RateLimitingFilter.countsTowardsLimit` **no cuenta** las peticiones sin `Content-Type`, con uno mal formado o con un tipo de esa lista (compara tipo y subtipo, sin parámetros ni mayúsculas), y **cuenta todo lo demás**. Las que no cuentan nunca llegan al controlador, así que no gastan BCrypt ni la base de datos.

- **Por qué no «contar solo JSON», que parece lo obvio:** Spring MVC puede leer el cuerpo con más tipos que JSON. Cuando se hizo el arreglo, también con `application/yaml`, porque springdoc trae `jackson-dataformat-yaml` y Spring registraba su conversor solo. Contar solo JSON habría dejado probar contraseñas y crear cuentas **sin límite** con `Content-Type: application/yaml` (lo descubrió el agente `security` al comprobar el arreglo: un login YAML devolvía 204). Después se quitó el conversor YAML (capítulo 13, «Los cuerpos solo se leen en JSON»): un YAML ya da 415, **pero sigue contando**, y el filtro no depende de qué conversores haya. Lección: **una lista blanca de lo que «cuenta» es frágil si no controlas qué acepta el que viene después; aquí es más seguro excluir solo lo que se sabe inofensivo.**
- **Por qué otra web no puede gastar el presupuesto con un tipo que sí cuenta:** cualquier otro `Content-Type` obliga al navegador a hacer un *preflight*, y sin CORS el servidor no lo autoriza.
- **Verificación del correo.** `POST /api/auth/email-verification` (confirmar, `streambox.security.rate-limit.email-verification.*`, 20 cada 15 min) y `POST /api/auth/email-verification/resend` (reenviar, `…email-verification-resend.*`, 5 por hora) llevan cuerpo JSON y siguen **la misma regla del `Content-Type` que login y registro**, cada una con su contador (agotar los reenvíos no impide confirmar). El token del enlace tiene 256 bits, así que el límite de la confirmación no es contra la fuerza bruta (imposible) sino contra el abuso: cada intento consulta la base de datos. El del reenvío evita que el servidor sirva para inundar buzones ajenos. **Este 429 es por IP y no revela nada** de ningún email; el límite **por email** del reenvío lo pone el servicio y es **silencioso** (el 202 de siempre, sin mandar nada), porque un 429 por email delataría qué emails tienen una cuenta pendiente. Las reglas `permitAll` y los límites se pusieron **antes que los endpoints** (hasta que existan, responden 404). Son públicas **solo con `POST`** (cualquier otro método pide token) y **no exigen `X-Requested-With`**, como login y registro: no hay sesión que proteger ni cookies que cambiar, el token o el email los pone quien envía la petición (otra web no gana nada enviándolos en nombre de la víctima) y, sin CORS, solo podría mandar `POST` «simples», que no gastan el límite y acaban en 415. Por lo mismo, `JwtAuthenticationFilter` **ignora la cookie de sesión** en ellas (si no, quien tuviera una sesión abierta recibiría un 403 CSRF).
- **«He olvidado mi contraseña».** `POST /api/auth/password-reset` (pedir el enlace, `streambox.security.rate-limit.password-reset.*`, 5 por hora, como el reenvío: cada petición puede mandar un correo) y `POST /api/auth/password-reset/confirm` (`…password-reset-confirm.*`, 20 cada 15 min, como la confirmación del correo: contra el abuso, no contra la fuerza bruta, y con margen para corregir una contraseña rechazada por la política sin gastar el token). Exactamente las mismas reglas que la verificación del correo: la del `Content-Type`, un contador por ruta, públicas solo con `POST`, sin `X-Requested-With` y con la cookie de sesión ignorada (por qué, en 10.5). En Docker o el E2E se cambian con `STREAMBOX_SECURITY_RATE_LIMIT_PASSWORD_RESET_MAX_REQUESTS` y `STREAMBOX_SECURITY_RATE_LIMIT_PASSWORD_RESET_CONFIRM_MAX_REQUESTS` (lo comprueba `RateLimitPropertiesValidationTest`).
- **La red de seguridad:** `RateLimitingContentTypeIntegrationTest` comprueba que ningún conversor de Spring sabe leer `LoginRequest` ni `CreateUserRequest` desde un tipo que no cuenta, y que todo tipo desde el que alguno los lee sí cuenta. Si mañana se añade un conversor de formularios, ese test falla.

### 11.1 `SlidingWindowCounter`: el algoritmo

Las dos protecciones usan el mismo contador de **ventana deslizante**. Para cada clave (una IP o un email) guarda una cola con los instantes de sus eventos recientes:

```
Ventana: 1 minuto. Máximo: 10.
IP 1.2.3.4 → [12:00:05, 12:00:07, 12:00:30, ...]
```

- **`tryAcquire(clave, max)`**: primero tira de la cola los eventos más antiguos que la ventana; si quedan menos de `max`, apunta el nuevo y devuelve `true`; si no, devuelve `false` **sin apuntarlo**. Así, un cliente que espera recupera el acceso (las peticiones rechazadas no alargan el bloqueo).
- **`retryAfter(clave)`**: cuánto falta para que el evento más antiguo salga de la ventana, es decir, para que se libere un hueco.
- **`reserve` / `confirm` / `reset`**: los usa el bloqueo por cuenta. `reserve` aparta el intento antes de comprobar la contraseña (devuelve una `Reservation` con id), `confirm` lo deja apuntado como fallo y devuelve su **posición real** en la ventana, y `reset` borra los fallos tras un login correcto. No hay un tercer desenlace: el login de una cuenta pendiente se cierra con `confirm`, como un fallo (10.4, punto 6).
- **¿Por qué la posición real y no el número de la reserva?** Durante los ~100 ms de BCrypt pueden pasar cosas: un login correcto simultáneo borra la cola entera, o caduca un fallo antiguo. Si se decidiera con el número obtenido al reservar, de cinco intentos simultáneos en los que el primero acierta, los otros cuatro responderían 3, 2, 1 y un 429 con la cuenta sin bloquear. `confirm` vuelve a apuntar la reserva si un acierto la borró (con el mismo id, para no contarla dos veces).
- **Tope de claves (`streambox.security.rate-limit.max-keys`, 100 000 por contador).** Antes solo se borraban las claves caducadas cada 500 operaciones, pero una ventana larga (la de registro dura 1 hora) deja vivas todas las claves nuevas: un atacante con muchísimas IPs distintas podía llenar el *heap*. Ahora el mapa es un `LinkedHashMap` ordenado por el **último evento registrado**; en cada operación se purgan las caducadas desde la cabeza (se para en la primera viva, así que cuesta poco) y, si aun así está lleno, se **expulsa la clave con la actividad más antigua**. Se prefirió olvidar claves viejas a rechazar las nuevas: rechazarlas dejaría a cualquier usuario nuevo sin poder entrar ni registrarse mientras dure el ataque. Contrapartida: con más de `max-keys` claves distintas en una misma ventana se puede olvidar el contador de otro; por eso las IPv6 se agrupan (ver abajo). Con los valores por defecto el peor caso ronda los 30 MB por contador.
- **IPv6 por /64.** Un atacante con IPv6 suele controlar un bloque `/64` entero (2⁶⁴ direcciones) y rotar dentro de él para no repetir clave. `ClientAddress.counterKey` convierte cualquier IPv6 en la clave de su `/64` (`2001:db8:1:2::/64`), trata `::ffff:a.b.c.d` como la IPv4 `a.b.c.d` y deja la IPv4 como está (una clave por dirección). **Nunca resuelve nombres (DNS):** `InetAddress.getByName` solo trata un texto como literal IPv6 si empieza por un dígito hexadecimal, `:` o `[`, y cualquier otra cadena iría al DNS; por eso solo se analiza texto con hexadecimales, `:` y `.` (más una zona `%eth0` opcional, que se descarta) y se entrega entre corchetes, de modo que un texto raro devuelve error en vez de consultar un servidor. Cualquier otra cadena se usa tal cual como clave.
- **`synchronized`**: todos los métodos están sincronizados porque Tomcat atiende muchas peticiones a la vez en hilos distintos.

**¿Por qué «deslizante»?** Con una ventana fija (por ejemplo, «10 por minuto natural»), un atacante podría hacer 10 intentos a las 12:00:59 y otros 10 a las 12:01:00. La ventana deslizante mira siempre «los últimos 60 segundos» desde ahora.

### 11.2 La «IP conocida»: que el bloqueo no se pueda usar como arma contra el titular

**El problema (auditoría de seguridad, octubre de 2026).** El bloqueo por cuenta rechaza el login aunque la contraseña sea correcta. Un anónimo que sepa el email de otra persona (el registro responde «el correo ya está en uso») solo necesita **5 fallos cada 15 minutos**, unas 20 peticiones por hora desde una sola IP, para mantener esa cuenta bloqueada **indefinidamente**: cada vez que caduca un fallo, ocupa el hueco. Con el email del administrador, la aplicación se queda sin nadie que gestione el catálogo. Se reprodujo con una prueba sobre `LoginAttemptService` y un reloj simulado: 480 peticiones del atacante en 24 h simuladas y los 288 intentos del titular rechazados.

**La solución.** Una IP pasa a ser **«conocida» para una cuenta** cuando alguien ha iniciado sesión con éxito en ella desde esa IP (contraseña verificada: un intento fallido o un email inexistente nunca «conocen» una IP). Cuando entra un intento:

| Origen del intento | Contador que se usa | Qué pasa con los fallos |
| :--- | :--- | :--- |
| IP **desconocida** | El de la cuenta (`email`), como siempre | Bloquean a las IPs desconocidas; **no** afectan a las conocidas |
| IP **conocida** | El suyo propio (`email\|ip`), con los mismos límites (5 en 15 min) | Solo bloquean a esa IP; **no** afectan a la cuenta ni a otras IPs |

Así el titular sigue entrando desde su casa aunque un atacante tenga la cuenta bloqueada para el resto del mundo. El atacante no puede hacer que su IP sea «conocida» sin conocer la contraseña, y adivinar contraseñas desde una IP conocida sigue limitado a 5 fallos por 15 minutos (más el límite por IP del filtro). **Pero no es un cierre total:** protege al titular que ya ha entrado antes desde esa IP (ver las limitaciones de abajo).

- **Respuestas idénticas desde la misma IP.** Los códigos, mensajes y cabeceras (401 con `remainingAttempts`, 429 `ACCOUNT_LOCKED`) son idénticos para IP conocida o desconocida y para email existente o inexistente **cuando se consulta desde la misma IP**; el 429 no revela si la IP era conocida (lo comprueban los tests). **Excepción conocida (revisión independiente de `qa`, octubre de 2026):** si el atacante comparte salida con el titular (NAT móvil, red de empresa o campus, VPN, un `/64` compartido), su IP *sí* es conocida para la cuenta, y entonces puede (a) distinguir si esa cuenta tiene un login correcto reciente desde esa IP, cruzando dos orígenes (llena el contador de la cuenta desde otra IP y mira si desde la IP compartida recibe 401 o 429), y (b) puede gastar hasta **10 fallos por ventana desde esa IP en lugar de 5** (5 en el contador de la cuenta mientras la IP era desconocida y otros 5 en el de `email|ip` desde que el titular la «conoce»). Requiere estar co-localizado con la víctima y unos 6 intentos por sonda; no filtra contraseñas.
- **La IP sale de `request.getRemoteAddr()`** (el mismo criterio que `RateLimitingFilter`; nunca se lee `X-Forwarded-For` a mano). `AuthController` la pasa a `AuthenticationService.login(email, password, clientIp)`.
- **`KnownIpRegistry`** guarda por cuenta un conjunto acotado: máximo 5 IPs (`streambox.security.rate-limit.lockout.max-known-ips`), expulsando la más antigua, con caducidad de 30 días desde el último acierto (`…lockout.known-ip-ttl`), y como mucho `max-keys` cuentas. Solo crece con logins correctos de cuentas reales.
- **Cambiar la contraseña o cerrar sesión en todos los dispositivos olvida las IPs conocidas** (revisión de `qa`, plan §2.5). Sin esto, quien entró con la contraseña robada conservaba 30 días su IP conocida y, desde ella, seguía probando la contraseña nueva con su propio contador, sin sufrir el bloqueo de la cuenta. `PasswordChangeService` llama a `LoginAttemptService.forgetKnownIpsExcept(email, ip)` **después de confirmar la transacción** (si se deshace, la contraseña antigua sigue valiendo y sus IPs también) y deja como única conocida la IP de esa petición (`getRemoteAddr()`, por `/64` en IPv6): el cambio exige la contraseña actual verificada desde ahí, la misma prueba que un login correcto, y así el intruso recién expulsado no puede dejar fuera al titular bloqueando la cuenta. `AuthController.logoutAll` llama a `forgetKnownIps(email)` tras revocar las sesiones y **no** re-registra ninguna IP: esa petición solo prueba un JWT válido, no la contraseña (quien robara la cookie haría conocida su IP). Los contadores `email|ip` de las IPs olvidadas no se borran: dejan de usarse y caducan solos en la ventana. Tests: `KnownIpForgetIntegrationTest`.
- **Restablecer la contraseña («He olvidado mi contraseña») borra además todos los fallos** de la cuenta: `LoginAttemptService.clearFailures(email)` vacía el contador de la cuenta y los `email|ip` de **todas** sus IPs (conocidas o ya olvidadas), y se llama junto con `forgetKnownIpsExcept(email, ip)` tras el commit (el orden da igual; la IP que se conserva es la de quien confirma, como en el cambio de contraseña del perfil: sección 10.6). Quien confirma ha demostrado que controla el buzón y acaba de fijar la contraseña: suele llegar ahí justo **después** de quedarse bloqueado, y sin esto la contraseña nueva le daría 429 durante la ventana. No abre nada a un atacante: solo lo provoca un token válido del correo, y quien lo tiene ya puede fijar la contraseña que quiera. Aquí sí se borran los `email|ip`: si el titular vuelve a entrar desde una IP olvidada, esa IP vuelve a ser conocida y se encontraría con los fallos antiguos (los del intruso, p. ej.). Para encontrarlos se recorren las claves del contador (`SlidingWindowCounter.resetMatching`, hasta `max-keys`), aceptable en una operación tan rara; se compara hasta el **último** `|` (una IP no lo contiene), así que otra cuenta cuyo email empiece por este y un `|` no se toca. Tests: `LoginAttemptServiceKnownIpTest`.
- **Limitaciones.** Un administrador con IP dinámica o móvil, un reinicio, la caducidad de 30 días o un dispositivo nuevo hacen que su IP sea desconocida, y entonces el ataque original sigue funcionando contra su primer login. **Desde el 2026-11-16 lo cubre la cookie de dispositivo (11.2 bis)** para cualquier navegador en el que el titular ya haya iniciado sesión; las IPs conocidas quedan como respaldo para quien entra sin ella. El estado vive en memoria (se pierde al reiniciar, como los contadores: tras un reinicio nadie es «conocido» hasta su siguiente acierto). Un **primer** login desde una IP nueva mientras la cuenta está bloqueada sigue rechazado hasta que caduque el bloqueo, y se puede seguir bloqueando a propósito para las IPs desconocidas. Tras un proxy, un NAT o un `/64` compartido, la «IP conocida» es la del grupo: quien la comparta con el titular comparte su contador.

### 11.2 bis La cookie de dispositivo (ADR 0014)

**Por qué.** La IP conocida (11.2) falla justo cuando más falta hace: desde una red nueva, tras un reinicio del backend o bajo una IP compartida. Lo que identifica de verdad «el navegador en el que el titular ya entró» es algo que guarda **ese navegador**: es el patrón *device cookies* de OWASP.

**Cómo funciona.**

1. **Emisión.** Tras un login correcto (contraseña verificada de una cuenta confirmada), `AuthenticationService.login` pide a `DeviceCookieService` una cookie y `AuthController` la entrega como **`streambox_device`**: `HttpOnly`, `SameSite=Strict`, `Secure` según `streambox.auth.cookie.secure`, **`Path=/api/auth`** (como el *refresh token*: solo viaja a las rutas de `/api/auth` —login, refresh, logout, logout-all, verificación del correo y restablecimiento de la contraseña—, nunca al resto de la API; solo el login la lee) y `Max-Age` de 30 días (`streambox.security.device-cookie.ttl`, validado al arrancar entre 1 s y 400 días, el tope de los navegadores). Si el navegador ya traía una cookie válida, se **renueva conservando su id de dispositivo**. El logout normal no la borra: el navegador sigue siendo de confianza.
2. **Formato.** `v1.<payload>.<firma>`, en Base64URL. El payload es `idUsuario:tokenVersion:idDispositivo:emitidaEn`: el id de dispositivo son 16 bytes de `SecureRandom` y **no hay email** ni otro dato personal. La firma es **HMAC-SHA256** de `v1.<payload>` (la versión va firmada).
3. **Clave.** Se deriva una vez al arrancar: HMAC-SHA256 con el `JWT_SECRET` como clave sobre la etiqueta fija `streambox:device-cookie:v1`. Es la **separación de dominio**: no hace falta otra variable de entorno y, aun así, la clave es distinta de la de los JWT, de modo que una firma de un contexto nunca vale en el otro.
4. **Login.** `AuthenticationService` ya lee el usuario (`findByEmail`) antes de reservar el intento, así que valida la cookie contra él **sin consultas nuevas** (`DeviceCookieService.deviceIdFor`): firma correcta (comparada en tiempo constante con `MessageDigest.isEqual`), no caducada, emitida para **ese** id de usuario, con su `token_version` **actual** y de una cuenta con el **correo confirmado** (una pendiente ni la obtiene ni la usa: hoy no puede tenerla, pero la regla está en el código como defensa en profundidad, hallazgo BAJA-2 de la revisión de la PR #33). Con una cookie válida, `LoginAttemptService.reserveAttempt(email, ip, deviceId)` reserva en el contador **`email|dispositivo`** (mismos 5 fallos en 15 minutos); sin ella, sigue la lógica de 11.2 exactamente igual.
5. **Revocación.** «Cerrar sesión en todos los dispositivos», cambiar o restablecer la contraseña y confirmar el correo suben `users.token_version` (10.4 bis), así que todas las cookies anteriores dejan de valer **sin guardar nada en el servidor y aunque se reinicie**. Cambiar la contraseña (`PasswordController`) y restablecerla (`PasswordResetController`) emiten en esa misma respuesta una cookie **nueva** con la versión ya subida: esas peticiones prueban la contraseña o el buzón, el mismo criterio que conserva la IP de quien las hace en 11.2.

| Cookie presentada | Contador del login | Resultado |
| :--- | :--- | :--- |
| Ninguna, o una que no vale por cualquier motivo | IP conocida (`email\|ip`) o el de la cuenta (`email`) | Igual que antes de existir la cookie |
| Válida para esta cuenta | `email\|dispositivo` | No le afecta el bloqueo de la cuenta; sus fallos solo bloquean a ese navegador |
| Válida, pero de **otra** cuenta | Como si no hubiera | Igual que antes |

**Qué garantías se mantienen.**

- **Cualquier cookie que no vale es una cookie ausente:** vacía, de más de 256 caracteres, mal formada, de otra versión, con la firma mal, caducada, emitida «en el futuro» (más de 5 minutos), de otra cuenta, con una `token_version` antigua o de una cuenta pendiente de confirmar el correo. Nunca da un error ni una respuesta distinta, y la firma se calcula aunque el email no exista, para que el trabajo no dependa de ello. Así, para quien no tiene una cookie válida, **las respuestas son idénticas a las de 11.2** (también entre email existente e inexistente).
- **La fuerza bruta sigue limitada:** la cookie solo la tiene quien ya entró con la contraseña, y aun con ella el contador propio corta a los 5 fallos.
- **Memoria acotada:** solo se crean claves `email|dispositivo` a partir de cookies firmadas, y el contador está limitado por `max-keys`, como los demás.
- **Varias cookies con el mismo nombre (*cookie tossing*, hallazgo QA-DC-2).** Quien controle un subdominio hermano puede plantar una `streambox_device` con `Domain=` del dominio padre y una ruta más específica (`/api/auth/login`), y el navegador la envía **delante** de la legítima. Antes solo se miraba la primera, así que la basura anulaba la buena y el titular volvía a quedar expuesto al bloqueo. Ahora el login prueba hasta **5** candidatas (`DeviceCookieService.MAX_CANDIDATES`) y usa la primera válida **para esa cuenta**. ¿Por qué 5? Un subdominio solo puede colocar tres por delante (`/api/auth/login`, `/api/auth/` y `/api/auth`), así que la legítima queda como mucho cuarta; 5 deja margen y acota el trabajo a 5 HMAC aunque lleguen cientos de cookies. Se comprueban siempre todas las candidatas hasta el tope, sin parar en la primera válida, para que el trabajo no dependa de si la cuenta existe. **El *refresh token* no se trata igual** (10.4 bis): con él se sigue usando solo la primera cookie.

**Limitaciones.**

- Una cookie por navegador: con varias cuentas en el mismo navegador, solo la del último login tiene cookie.
- Quien robe la cookie no se autentica con ella (no es una credencial de sesión), pero obtiene un presupuesto propio de 5 fallos por ventana para esa cuenta hasta que el titular cierre sesión en todos los dispositivos o cambie la contraseña. Un XSS no puede leerla (`HttpOnly`).
- **Una copia robada comparte contador con el original** (limitación aceptada, BAJA-1 de la revisión de la PR #33; razonada en el ADR 0014). El id de dispositivo se conserva al renovar, así que la copia y la cookie del titular son el mismo «dispositivo»: con 5 fallos usando la copia, quien la robó bloquea al titular en ese navegador 15 minutos, y la IP conocida no le salva (con cookie válida manda el contador del dispositivo). Exige acceso al equipo y se corta con «Cerrar sesión en todos los dispositivos», cambiando la contraseña o borrando las cookies. No se da un id nuevo en cada login porque rompería la idea de «mismo navegador» y regalaría 5 intentos más por cada cookie vieja guardada.
- Rotar el `JWT_SECRET` invalida todas las cookies de dispositivo.
- Un **primer** login desde un navegador nuevo durante un bloqueo sigue rechazado: es el límite deliberado para que el bloqueo siga protegiendo. «He olvidado mi contraseña» lo resuelve, porque además borra los fallos de la cuenta.

**Tests:** `DeviceCookieServiceTest` (firmado y validación), `LoginAttemptServiceDeviceTest` (contador por dispositivo) y `DeviceCookieLoginIntegrationTest` (el titular entra con la cuenta bloqueada, la fuerza bruta sigue limitada, revocación, atributos de la cookie y respuestas idénticas sin cookie válida).

### 11.3 Limitaciones conocidas

- **Vive en memoria.** Si la aplicación se ejecuta en varias copias (réplicas), cada una lleva su cuenta y el límite real se multiplica; un reinicio lo pone a cero. Para escalar habría que moverlo a un almacén compartido como Redis.
- **La IP.** Se usa `request.getRemoteAddr()`. Detrás de un proxy inverso (nginx, un balanceador) esa IP sería la del proxy; por eso el perfil `prod` activa `server.forward-headers-strategy=native`, que hace que Tomcat lea la IP real de la cabecera `X-Forwarded-For`. **Nunca se lee esa cabecera a mano**: un cliente podría falsificarla para evadir el límite. Si se pone otro proxy (p. ej. un terminador TLS) delante de nginx, hay que configurar `set_real_ip_from`/`real_ip_header` en nginx: de lo contrario todos los clientes compartirían IP y, con ella, el límite por IP y la «IP conocida».
- **Bloqueo como arma.** Alguien puede seguir bloqueando 15 minutos la cuenta de otra persona fallando su login a propósito, **pero ya no al titular que entra desde un navegador en el que ya inició sesión** (cookie de dispositivo, 11.2 bis) **ni desde una IP conocida** (11.2). Se acepta porque es temporal y acotado.

Los fallos se cuentan **también para emails que no existen**: si solo se contaran los existentes, el bloqueo delataría qué emails están registrados.

### 11.4 CAPTCHA contra bots (Cloudflare Turnstile)

Los límites anteriores frenan a quien insiste desde una IP o contra una cuenta, pero no a un bot que **rota IPs**: puede crear cuentas en masa o probar credenciales robadas de otras webs (*credential stuffing*), una o dos por cuenta, sin repetir nunca IP. Para eso está el CAPTCHA. Se eligió **Turnstile** (gratuito, sin rastreo publicitario y casi siempre invisible: no hay que marcar semáforos).

**Cómo funciona un CAPTCHA moderno.** El navegador carga un script de Cloudflare que, tras unas comprobaciones, entrega un **token** de un solo uso (caduca a los 300 s). El formulario lo envía con los datos (`captchaToken` en el JSON) y **el backend lo comprueba con Cloudflare** (`POST https://challenges.cloudflare.com/turnstile/v0/siteverify` con la clave secreta, el token y la IP). Comprobarlo en el servidor es lo que importa: el widget solo produce el token; un bot puede saltarse el frontend, pero no fabricar un token válido.

**Dónde se pide** (`security/captcha/`):

- **Registro** (`POST /api/users`): siempre que esté activado, y **antes** de mirar el email o el nombre (un nombre ocupado sin token da `CAPTCHA_REQUIRED`, no 409: el CAPTCHA no puede revelar nada). Los `VALIDATION_ERROR` salen antes y no gastan el token.
- **Login** (`POST /api/auth/login`): solo con **señales de ataque**, para no molestar al usuario normal (`LoginCaptchaPolicy`, `streambox.captcha.login.*`): 3 fallos en el contador de la cuenta (el bloqueo llega a los 5), 10 logins fallidos desde la IP (IPv6 por `/64`) o 100 en toda la aplicación en 15 minutos («modo ataque», la única señal que frena el *credential stuffing* con IPs rotadas). Solo una **cookie de dispositivo válida** (11.2 bis) libra de las señales por IP y global: solo le afectan los fallos de su propio contador. Una IP conocida (11.2) sin cookie recibe el reto como cualquier otra (ver «Sin enumeración»). Con la cuenta ya bloqueada no se pide reto: responde el 429 de siempre. La comprobación va **antes** de reservar el intento y de BCrypt, y fuera de toda transacción (la llamada a Cloudflare no retiene conexiones de la base).

**Errores** (`ErrorCode`, todos en `ErrorResponse`): 400 `CAPTCHA_REQUIRED` (falta el token), 400 `CAPTCHA_INVALID` (falso, caducado, ya usado, de otro dominio o de otro formulario: cada formulario tiene su `action`, `register` o `login`) y 503 `CAPTCHA_UNAVAILABLE` (Cloudflare no responde, contesta algo que no es 2xx o la clave del servidor está mal: se **falla cerrado**). Ninguno gasta intentos ni lleva `remainingAttempts`. Son 400 y no 401/403 porque un 401 del login significa «credenciales incorrectas» (y en otras rutas dispara la renovación de sesión) y un 403 es «sin permisos» o `CSRF_REJECTED`; aquí falta un dato del formulario.

**Sin enumeración.** La decisión de pedir el reto no depende de si el email existe (los fallos se cuentan igual para emails inexistentes y las señales de IP y global no miran el email) y hay un test que compara paso a paso un email registrado, uno inexistente y una cuenta pendiente con su contraseña correcta. **Por qué la IP conocida no libra del reto** (QA-CAP-1 y QA-CAP-8): se probó a librarla, para que el titular no tuviera que resolver el reto durante un «modo ataque», y se descartó. Quien compartiera IP con él (CGNAT, red de empresa, campus) activaba la señal por IP con unos 10 fallos propios y, a partir de ahí, cada email que probaba respondía 400 `CAPTCHA_REQUIRED` salvo los de cuentas usadas desde esa IP: una sonda **gratis** (no gasta intentos ni deja rastro en la cuenta probada), repetible (unos 600 emails por hora) y que se renueva sola. Era una enumeración masiva, no un oráculo dirigido. Un test (`CaptchaLoginSignalsIntegrationTest`) comprueba ahora que, desde esa IP, la cuenta conocida, otra existente y un email inexistente reciben exactamente la misma respuesta. **Limitación aceptada a cambio:** con la señal activa, el titular desde un navegador sin cookie de dispositivo debe resolver el reto; si su navegador no puede (bloqueador), espera a que la señal caduque (15 min). Mejora posible, no implementada: librar la IP conocida solo cuando la contraseña es correcta (responder `CAPTCHA_REQUIRED` a sus fallos y ejecutar BCrypt también en ese camino para igualar tiempos).

**El verificador** (`TurnstileCaptchaVerifier`, detrás de la interfaz `CaptchaVerifier`; `DisabledCaptchaVerifier` cuando está apagado): `RestClient` con el `HttpClient` del JDK (sin dependencias nuevas), 3 s para conectar y 5 s para leer, **sin seguir redirecciones** y exigiendo 2xx; comprueba `success`, la `action` del formulario y, si `STREAMBOX_CAPTCHA_ALLOWED_HOSTNAMES` tiene valor, el `hostname`. Los `error-codes` que son fallos del servidor (`invalid-input-secret`, `missing-input-secret`, `invalid-widget-id`, `invalid-parsed-secret`, `bad-request`, `internal-error`) dan 503 y un WARN, no un «token malo» que haría repetir el reto en bucle. **Nada secreto en el log** (QA-CAP-2): el formulario se envía como `StreamingHttpOutputMessage.Body`, cuyo `toString()` no lleva datos (con un `Map` o un `String`, el DEBUG de `DefaultRestClient` escribiría la clave secreta y el token), y además `logging.level.org.springframework.web.client.DefaultRestClient=INFO`.

**Configuración** (`CaptchaProperties`): `streambox.captcha.enabled` (`STREAMBOX_CAPTCHA_ENABLED`), `site-key` (pública), `secret-key` (solo por variable de entorno, nunca en git), `allowed-hostnames`, los *timeouts* y las señales del login. Apagado en `dev`, `test` y `e2e`; **encendido por defecto en `prod`**: sin las dos claves no arranca (desactivarlo exige `STREAMBOX_CAPTCHA_ENABLED=false`). El frontend lo descubre en tiempo de ejecución con `GET /api/auth/captcha` (público, también `HEAD`) → `{"enabled":true,"siteKey":"…"}`: así una misma imagen sirve para cualquier entorno, y la clave secreta nunca sale. Para desarrollo, Cloudflare publica claves de prueba: sitio `1x00000000000000000000AA`, secreta `1x0000000000000000000000000000000AA` (siempre pasa) o `2x0000000000000000000000000000000AA` (siempre falla).

**Docker.** El backend no tiene salida a Internet (sus redes son `internal`, 4.6) y Turnstile la necesita. Por eso `docker-compose.yml` fija `STREAMBOX_CAPTCHA_ENABLED: "false"` y no toca ninguna red, y el archivo opcional `docker-compose.captcha.yml` lo activa, exige las claves (`:?`) y añade **solo al backend** una red con salida (`captcha-egress`): `docker compose -f docker-compose.yml -f docker-compose.captcha.yml up -d`. Riesgo aceptado: esa red no se limita a Cloudflare; el paso siguiente (un proxy de salida con lista blanca) está explicado en el propio archivo. La CSP de nginx abre `https://challenges.cloudflare.com` en `script-src` y `frame-src`, nada más.

**Frontend** (`lib/turnstile.ts`, `hooks/useCaptcha.ts`, `components/TurnstileWidget.tsx`):

- El script (`api.js?render=explicit`) se carga con una promesa única, **solo** en registro (si `enabled`) y en login (solo tras un `CAPTCHA_REQUIRED`); el resto de la app nunca lo descarga. Sin SRI, porque Cloudflare lo actualiza en la misma URL: lo acota la CSP. Si tarda más de 15 s en descargarse, se da por fallido y se ofrece «Reintentar la verificación».
- La configuración va en TanStack Query (`captcha.config`, sin caducidad) y se guarda la última recibida, porque `queryClient.clear()` en cada cambio de sesión quitaba el widget con el token ya resuelto. `configState` distingue `ready`, `loading`, `error` (no llegó: «Comprueba tu conexión») y `disabled` (llegó y dice que no hay CAPTCHA). Si el servidor pide token con la configuración `disabled` (réplicas mal configuradas), el aviso lo dice tal cual y el botón **sigue disponible** (QA-CAP-6: antes era un callejón sin salida).
- **El botón de enviar nunca se bloquea por el CAPTCHA** (QA-CAP-7, guía `forms`): al pulsar se validan los campos con sus errores y, si solo falta el token, no se envía y el foco va al grupo «Verificación de seguridad», cuyo estado (región `role="status"`) dice qué falta. El grupo pinta el anillo con `:focus` y no solo `:focus-visible`, porque Chrome no pinta este último en un foco movido por código tras un clic.
- Token de un solo uso: tras **cada** envío que lo llevaba, salga lo que salga, se olvida y se hace `turnstile.reset()`; `refresh-expired: 'auto'` lo renueva al caducar. A los 15 s sin token, el texto cambia a «está tardando más de lo normal» con reintento; si Turnstile da error, el hueco del widget se pliega (`hidden`) y el aviso menciona el bloqueador de contenido.
- Sin CAPTCHA activado, la interfaz queda exactamente como antes. Los E2E lo desactivan (`STREAMBOX_CAPTCHA_ENABLED: 'false'` en `playwright.config.ts`, porque el backend hereda `process.env`) y nunca llaman a Cloudflare.

**Tests:** `security/captcha/` (`TurnstileCaptchaVerifierTest` y `…QaTest` con el cliente JDK real, `CaptchaPropertiesTest`, `CaptchaProfileDefaultsTest`, `LoginCaptchaPolicyTest` y `…QaTest`, `CaptchaGuardTest`, integración de registro, login, señales, modo ataque y el endpoint de configuración) y `AuthenticationServiceCaptchaTest`; en el frontend, `lib/turnstile.test.ts`, `pages/RegisterPage.captcha.test.tsx`, `pages/LoginPage.captcha.test.tsx` y `pages/captchaQa.test.tsx`, con el doble `test/fakeTurnstile.ts`. La CSP real con Turnstile se comprobó a mano con Docker y las claves de prueba (sin violaciones a 375 y 1280 px).

---

### 11.5 Límite de escrituras personales por usuario (`UserWriteRateLimitingFilter`)

**El problema.** Los límites anteriores protegen las rutas públicas. Las escrituras de una cuenta con sesión (valorar, dar «me gusta», guardar el progreso, añadir a «Mi lista», «Tus gustos», cambiar el nombre o el icono) no tenían ninguno. Una cuenta, o una sesión robada, podía mandar miles por segundo. Ejemplo real de la revisión de las valoraciones (BAJA-1, cap. 14.10): alternar la nota entre 1 y 5 sin parar no infla la media, pero cada cambio deja una tupla muerta en PostgreSQL, porque `rating` forma parte del índice y la actualización no puede ser HOT.

**El contrato:**

| | |
| :--- | :--- |
| Qué cuenta | Todo método salvo `GET`, `HEAD`, `OPTIONS` y `TRACE` sobre `/api/users/me` y `/api/users/me/**` (un método raro también cuenta: solo puede gastar el presupuesto el propio usuario) |
| Qué no cuenta | `PUT /api/users/me/password` (ver abajo), las lecturas, y todo lo que está fuera de `/api/users/me`: registro, `logout-all`, catálogo y administración |
| Clave | El id del usuario autenticado (`AuthenticatedUser`), **no la IP** |
| Límite | 60 por minuto, un único contador para todas esas rutas (`streambox.security.rate-limit.user-writes.*`; en Docker y E2E, `STREAMBOX_SECURITY_RATE_LIMIT_USER_WRITES_MAX_REQUESTS`) |
| Al superarlo | 429 `RATE_LIMIT_EXCEEDED` con `Retry-After`, el mismo formato que los límites por IP; las peticiones rechazadas no gastan |

**Decisiones (y por qué):**

- **Por usuario y no por IP.** Con sesión iniciada sabemos quién es. Por IP castigaríamos a todos los que comparten red (una oficina, una residencia tras un NAT), y un atacante con varias IPs se lo saltaría.
- **Por qué 60 por minuto.** El reproductor guarda cada 15 s (4 por minuto) y una persona no hace 60 acciones por minuto. El límite no frena a nadie legítimo y deja a una cuenta abusiva en un ritmo humano. El abuso total queda acotado además por el límite de registros por IP.
- **Va justo después de `JwtAuthenticationFilter`** (`addFilterAfter`; un test comprueba su posición en la cadena real). Necesita el usuario, y así llega después de la defensa CSRF. Una web ajena no puede gastar el presupuesto de la víctima: sin `X-Requested-With`, la escritura ya se ha cortado con un 403 `CSRF_REJECTED`. Tampoco gastan las peticiones sin sesión o con un token revocado (acaban en 401). No es un `@Bean`: se crea dentro de `securityFilterChain`, como `RequestBodySizeLimitFilter`, para que Spring Boot no lo registre también como filtro de servlet.
- **Rutas con `PathPatternRequestMatcher`**, como `RateLimitingFilter` (la lección del cap. 11 sobre `getRequestURI()`): `/api/users/%6De/likes/…` y las variantes con `;jsessionid` cuentan igual.
- **La excepción: el cambio de contraseña.** `PUT /api/users/me/password` ni cuenta ni se frena, por tres motivos:
  1. **Seguridad.** Con un contador compartido, una sesión robada podía agotar el presupuesto dando «me gusta» y dejar al titular sin poder cambiar la contraseña, que es precisamente su forma de echar al intruso (revoca todas las sesiones). Igual que `logout-all`, que tampoco cuelga de `/api/users/me`, tiene que funcionar siempre.
  2. **Tiene sus propios límites** (`PasswordChangeAttemptService`, por usuario): 5 fallos con la contraseña actual cada 15 minutos y, desde la revisión de `qa`, **10 intentos en total cada 15 minutos, sea cual sea el resultado** (`streambox.security.rate-limit.password-change-attempts.*`). El segundo hacía falta. Al sacar la ruta del contador general, los intentos con la contraseña actual **correcta** no los frenaba nada: «nueva = actual» costaba 2 BCrypt por petición, no escribía, no contaba como fallo y se podía repetir sin fin, también en paralelo (`qa` lo reprodujo con 30 peticiones seguidas). `PasswordChangeService` lo comprueba en su primera línea, antes de leer la cuenta y de cualquier BCrypt, y un acierto no lo vacía. Para el titular no empeora nada: quien robe la sesión sin conocer la contraseña ya podía agotar los 5 fallos.
  3. **El 429 de esa ruta habla solo del cambio de contraseña.** Si compartiera el contador general, la interfaz no podría decir qué lo ha provocado. Sus dos 429 comparten `code` (`RATE_LIMIT_EXCEEDED`) y se distinguen por el mensaje del servidor. El frontend muestra uno neutro pero específico, «Demasiados intentos de cambiar la contraseña…», sin cambiar el contrato de la API.
- **Las lecturas no se limitan** en esta versión. Son baratas, TanStack Query las cachea en el cliente, y el problema señalado eran las escrituras.

**Frontend.** Un 429 en estas escrituras ya no muestra «Demasiados intentos…» a secas, un texto pensado para el login que aquí pierde el contexto. `lib/api.ts` tiene `rateLimitAdvice(error)` y `actionErrorMessage(error, failure)`, que deciden por `status`/`code` (nunca por el texto). `toast.errorFrom(error, fallback)` compone «qué no se hizo» + la espera, por ejemplo: «No se pudo guardar el «Me gusta» de la película. Has hecho demasiados cambios en poco tiempo: espera 30 s y vuelve a intentarlo.» El 429 del propio refresh (`ApiError.fromSessionRefresh`) no se atribuye a «tus cambios». Login, registro y correo conservan su «Demasiados intentos…». El reproductor no reintenta antes de `Retry-After` (cap. 15 ter.3).

**Tests:**
- `UserWriteRateLimitingIntegrationTest`: cadena real, límite bajado a 3 y reloj ajustable. Comprueba:
  - la posición en la cadena;
  - que el 429 no llega al controlador (la nota no cambia);
  - el presupuesto compartido entre rutas y el separado por usuario;
  - que no gastan las lecturas, las peticiones sin cabecera CSRF, sin token o con un token revocado, ni las rutas ajenas;
  - que la ruta codificada cuenta;
  - la recuperación tras la ventana;
  - que la contraseña sigue llegando al controlador con el presupuesto agotado y conserva su propio 429.
- `UserWriteRateLimitingFilterTest`: unitario, con variantes de ruta y de método.
- `RateLimitPropertiesValidationTest`: enlace de la propiedad y de la variable de entorno.
- En el frontend, los Vitest de cada aviso y de `useProgressSaver`.

**Documentación OpenAPI.** `config/UserWriteRateLimitOpenApiCustomizer` añade el 429, con `Retry-After` y `ErrorResponse`, a las 22 operaciones no seguras de `/api/users/me` salvo `PUT /password`. Así no hay que repetir un `@ApiResponse` en cada controlador, y un endpoint personal nuevo queda documentado solo. Usa las mismas constantes que el filtro (`ME_PATH`, `SecurityConfig.PASSWORD_PATH`), y la cifra sale de `RateLimitProperties`: por eso `openapi.yaml` se genera con los límites por defecto (ver `docs/api/README.md`). Lo vigilan `OpenApiUserWriteRateLimitDocumentationIntegrationTest`, sobre el `/v3/api-docs` real (exactamente esas 22 operaciones), y `UserWriteRateLimitOpenApiCustomizerTest`.

**Limitación:** como el resto de contadores (11.3), vive en memoria. Con varias réplicas, el límite se multiplica.

## 12. Seguridad (IV): roles, administrador y «mis» recursos

### 12.1 Roles

Hay dos: `USER` y `ADMIN` (`entity/Role`). El `USER` consulta el catálogo y gestiona su lista; el `ADMIN` además crea, modifica y borra películas, géneros, series y episodios, usa las vistas de gestión `/api/admin/**` y lista usuarios.

### 12.2 Cómo se crea un administrador: `AdminAccountInitializer`

El registro público siempre crea `USER`. Los administradores solo se crean así:

1. Defines `ADMIN_EMAIL` y `ADMIN_PASSWORD` (y opcionalmente `ADMIN_USERNAME`) antes de arrancar.
2. Al arrancar, `AdminAccountInitializer.run` valida los datos (email con `@`, usuario de 3 a 50 caracteres).
3. Si ya existe un usuario con ese email **y es `ADMIN`**, **no lo toca** (nunca sobrescribe una contraseña) y **no valida la contraseña configurada**: validarla solo serviría para que una instalación que funcionaba dejara de arrancar al endurecerse la política. Si esa contraseña no cumple la política, escribe un aviso en el log **sin la contraseña ni la regla que falla** (sería una pista sobre la contraseña de una cuenta activa).
   - **Si existe una cuenta con ese email que NO es `ADMIN`, la aplicación no arranca**, con un error que nombra `ADMIN_EMAIL` y dice qué hacer (elegir otro email o corregir/eliminar esa cuenta). **Nunca se promueve** una cuenta existente. *Por qué (auditoría de octubre de 2026):* antes bastaba `existsByEmail` y se daba por hecho que «el administrador ya existe». Como el registro es público, un anónimo que adivinara el email (o registrara el usuario `admin`) antes de que el operador configurase `ADMIN_*` dejaba la instancia **sin administrador** y con un log INFO que afirmaba lo contrario. Ahora el fallo es ruidoso, no silencioso.
   - El mensaje también sugiere la salida si lo que quieres es arrancar sin administrador: dejar `ADMIN_EMAIL`/`ADMIN_PASSWORD` vacíos.
   - Si el nombre de usuario lo tiene otra cuenta, también falla, con un mensaje que nombra `ADMIN_USERNAME`.
   - La carrera entre «comprobar» y «guardar» (otra réplica, un registro simultáneo) se traduce al mismo error claro; si lo que ya existe es un `ADMIN` con ese email, no es un error.
4. Si no existe, comprueba que `ADMIN_PASSWORD` cumple **la misma política que el registro** (capítulo 10.5). Si no, **la aplicación no arranca** y el error dice qué regla falla, nunca la contraseña. Después lo crea con rol `ADMIN`, la contraseña cifrada y **el correo ya verificado** (`email_verified_at` con el `Clock` de la aplicación): el email no lo escribió un desconocido en el registro, sino quien despliega la aplicación, y si naciera pendiente el login lo rechazaría (el 401 de un fallo, 10.4 punto 6).
5. **Si el `ADMIN` ya existía con el correo pendiente** (no debería: la `V9` verificó a todos los `ADMIN`; solo pasa si alguien le puso el rol a mano a una cuenta pendiente), se verifica con `UserRepository.markEmailVerified` (un `UPDATE` de esa columna, en su propia transacción) y se avisa en el log. Nunca se hace con una cuenta `USER`: esa sigue abortando el arranque (punto 3).

Sin esas variables, no hace nada. Por eso, en el día a día, no tienes que preocuparte de él.

### 12.3 `/api/users/me/...` y por qué no hay ids de usuario en la URL

Los endpoints personales son `/api/users/me`, `/api/users/me/favorites/...`, `/api/users/me/likes/...`, `/api/users/me/genres` (y `/options`) y `/api/users/me/recommendations`. El usuario se obtiene **del token**, nunca de la URL:

```java
@GetMapping
public List<MovieResponse> getFavorites(@AuthenticationPrincipal AuthenticatedUser principal) {
    return favoriteService.getFavorites(principal.id());
}
```

`@AuthenticationPrincipal` le pide a Spring el objeto que `JwtAuthenticationFilter` guardó en el contexto de seguridad.

**¿Por qué?** Si la ruta fuera `/api/users/{userId}/favorites`, bastaría con cambiar el número para ver o modificar la lista de otra persona. Es la vulnerabilidad más común en APIs y se llama **IDOR** o **BOLA** (*Insecure Direct Object Reference* / *Broken Object Level Authorization*). Con `/me` y el id del token, es imposible por diseño: no hay ningún parámetro que manipular.

---

## 13. Controladores, validación y DTOs

### 13.1 Endpoints

| Método | Ruta | Rol | Controlador → servicio |
| :--- | :--- | :--- | :--- |
| `POST` | `/api/auth/login` | Público | `AuthController.login` → `AuthenticationService.login` |
| `POST` | `/api/auth/logout` | Público | `AuthController.logout` |
| `POST` | `/api/users` | Público | `UserController.createUser` → `RegistrationService.register` (202 siempre igual; cuenta pendiente de confirmar el correo; §10.5) |
| `POST` | `/api/auth/email-verification` | Público | `EmailVerificationController.confirm` → `EmailVerificationService.confirm` (204; 400 `INVALID_VERIFICATION_TOKEN`) |
| `POST` | `/api/auth/email-verification/resend` | Público | `EmailVerificationController.resend` → `EmailVerificationService.resend` (202 siempre igual) |
| `POST` | `/api/auth/password-reset` | Público | `PasswordResetController.requestPasswordReset` → `PasswordResetService.request` (202 siempre igual; envía el enlace si hay cuenta; §10.6) |
| `POST` | `/api/auth/password-reset/confirm` | Público | `PasswordResetController.confirmPasswordReset` → `PasswordResetService.confirm` (204 sin cookies; 400 `INVALID_RESET_TOKEN` o `VALIDATION_ERROR` en `newPassword`, que no gasta el token; §10.6) |
| `GET` | `/api/admin/e2e/emails?to=` | ADMIN, **solo con el perfil `e2e`** | `E2eEmailInboxController` (bandeja en memoria para los tests; oculto en el OpenAPI; §10.5) |
| `GET` | `/api/users/me` | Autenticado | `UserController.getCurrentUser` → `UserService.getCurrentUser` (`CurrentUserResponse`: incluye `avatar`, clave o `null`, y `genresOnboardingPending`; §14.9) |
| `PATCH` | `/api/users/me` | Autenticado | `UserController.updateCurrentUser` → `UserService.updateProfile` (nombre y/o avatar; id del token; responde el `CurrentUserResponse` completo, igual que el `GET`) |
| `GET` | `/api/users` | ADMIN | `UserController.getUsers` |
| `GET` | `/api/movies` | Autenticado | `MovieController.getMovies` (paginado) |
| `GET` | `/api/movies/{id}` | Autenticado | `MovieController.getMovieById` |
| `GET` | `/api/movies/search` | Autenticado | `MovieController.searchMovies` (paginado, filtros) |
| `GET` | `/api/movies/{id}/similar?limit=` | Autenticado | `MovieController.getSimilarMovies` → `MovieService.getSimilarMovies` (lista, no página; §14.7) |
| `GET` | `/api/series/{id}/similar?limit=` | Autenticado | `SeriesController.getSimilarSeries` → `SeriesService.getSimilarSeries` (lista; solo series con episodios; §14.7 bis) |
| `POST` | `/api/movies` | ADMIN | `MovieController.createMovie` |
| `PUT` | `/api/movies/{id}` | ADMIN | `MovieController.updateMovie` |
| `DELETE` | `/api/movies/{id}` | ADMIN | `MovieController.deleteMovie` |
| `GET` | `/api/genres` | Autenticado | `GenreController.getGenres` |
| `POST` | `/api/genres` | ADMIN | `GenreController.createGenre` |
| `PUT` | `/api/genres/{id}` | ADMIN | `GenreController.updateGenre` |
| `DELETE` | `/api/genres/{id}` | ADMIN | `GenreController.deleteGenre` |
| `GET` | `/api/users/me/favorites` | Autenticado | `FavoriteController.getFavorites` |
| `POST` / `DELETE` | `/api/users/me/favorites/{movieId}` | Autenticado | Añadir / quitar por id |
| `POST` / `DELETE` | `/api/users/me/favorites/by-title?title=` | Autenticado | Añadir / quitar por título exacto |
| `DELETE` | `/api/users/me/favorites` | Autenticado | Vaciar la lista |
| `GET` | `/api/series`, `/api/series/search`, `/api/series/{id}` | Autenticado | `SeriesController` (solo series con episodios; capítulo 15 bis) |
| `POST` / `PUT` / `DELETE` | `/api/series[/{id}]` | ADMIN | `SeriesController` → `SeriesService` |
| `POST` / `PUT` / `DELETE` | `/api/series/{id}/episodes[/{episodeId}]` | ADMIN | `EpisodeController` → `EpisodeService` |
| `GET` | `/api/admin/series[/{id}]` | ADMIN | `AdminSeriesController` (incluye series sin episodios) |
| `GET` / `DELETE` | `/api/users/me/favorites/series` | Autenticado | `SeriesFavoriteController`: listar / vaciar las series de la lista |
| `POST` / `DELETE` | `/api/users/me/favorites/series/{seriesId}` | Autenticado | Añadir / quitar una serie |
| `GET` | `/api/users/me/likes/movies`, `/api/users/me/likes/series` | Autenticado | `LikeController` → `LikeService`: «Te gusta», la más reciente primero (series solo con episodios; §14.9) |
| `PUT` / `DELETE` | `/api/users/me/likes/movies/{movieId}`, `/api/users/me/likes/series/{seriesId}` | Autenticado | Dar / quitar «me gusta»: 204 idempotente; `PUT` da 404 si el título no existe (o la serie no tiene episodios); `DELETE` nunca 404 |
| `GET` | `/api/users/me/genres` | Autenticado | `FavoriteGenreController.getFavoriteGenres` → `FavoriteGenreService.getFavoriteGenres` («Tus gustos»: `GenreResponse[]` por nombre, solo los que siguen teniendo títulos visibles; §14.9) |
| `GET` | `/api/users/me/genres/options` | Autenticado | `FavoriteGenreController.getFavoriteGenreOptions` → `FavoriteGenreService.getGenreOptions` (géneros con algún título visible, por nombre) |
| `PUT` | `/api/users/me/genres` | Autenticado | `FavoriteGenreController.replaceFavoriteGenres` → `FavoriteGenreService.replaceFavoriteGenres` (`{ "genreIds": [...] }`: vacía o 3–5 ids; 200 con la lista guardada; cierra la pregunta de bienvenida; 400 `VALIDATION_ERROR` en `validationErrors.genreIds`) |
| `GET` | `/api/users/me/recommendations?limit=` | Autenticado | `RecommendationController` → `RecommendationService` → `Recommender` (`GenreBasedRecommender`; `basis` = `NONE`/`GENRES`/`LIKES`/`GENRES_AND_LIKES`); §14.9 |

Películas y series comparten la construcción de la paginación (`controller/PageableFactory`: lista blanca de `sort`, `direction`, desempate por `id` y control de desbordamiento de `page × size`).

### 13.2 Cómo es un controlador

```java
@PostMapping
@ResponseStatus(HttpStatus.CREATED)                     // 201 si todo va bien
@Operation(summary = "Crea una película", ...)         // documentación Swagger
public MovieResponse createMovie(@Valid @RequestBody MovieRequest request) {
    return movieService.createMovie(request);
}
```

- **`@RestController`** en la clase: cada método devuelve datos (convertidos a JSON), no páginas HTML.
- **`@RequestBody`**: Jackson convierte el JSON del cuerpo en un `MovieRequest`.
- **`@Valid`**: antes de entrar al método, se comprueban las anotaciones de validación del DTO. Si alguna falla, el método **no se ejecuta** y se responde 400.
- **`@ResponseStatus`**: el código HTTP de éxito (201 en altas, 204 en borrados). El proyecto devuelve el DTO directamente en lugar de `ResponseEntity`, que solo haría falta para respuestas con cabeceras o estados variables.
- **Sin lógica**: el controlador solo traduce HTTP ⇄ llamadas al servicio.

### 13.3 Validación (Bean Validation)

Las reglas viven en los DTOs de petición. Por ejemplo, `MovieRequest` (simplificado: en el código cada anotación lleva su `message`):

```java
public record MovieRequest(
    @NotBlank @Size(max = 150) String title,
    @NotBlank @Size(max = 1000) String description,
    @NotNull @Min(1) Integer duration,
    @NotNull @Min(1888) @Max(2100) Integer releaseYear,
    @NotBlank @Size(max = 500) @HttpsUrl(allowLocalCovers = true, maxLength = 500) String imageUrl,
    @Size(max = 500) @HttpsUrl(maxLength = 500) String videoUrl,       // opcional (V6)
    @Size(max = 500) @YouTubeUrl(maxLength = 500) String trailerUrl,   // opcional, solo YouTube
    @NotEmpty @Size(max = 20) Set<@NotNull Long> genreIds) { }
```

**Todas las restricciones llevan su mensaje en español.** Sin `message`, Hibernate Validator usa el suyo, que depende del idioma de la JVM: en un servidor en inglés el cliente recibía «must not be blank». En `MovieRequest` los textos son **literalmente los del formulario del panel** (`frontend/src/lib/movieValidation.ts`: «El título es obligatorio», «La sinopsis es obligatoria», «Indica la duración en minutos», «El año debe estar entre 1888 y 2100», «La URL de la portada es obligatoria», «Elige al menos un género»…), en constantes del propio `record`, para que el administrador lea lo mismo lo detecte el cliente o el servidor. Lo mismo en el registro y el login («El correo electrónico es obligatorio», «La contraseña es obligatoria»…).

**Ids de género nulos:** `Set<@NotNull Long>` (en películas y series) convierte `"genreIds": [1, null]` en un 400 `VALIDATION_ERROR` («Los identificadores de género no pueden ser nulos»). Antes, en películas, el nulo llegaba a `findAllById`, que no admite ids nulos, y el cliente recibía un **500**.

**Longitud del email (registro y login):** como mucho 100 caracteres, la columna `users.email VARCHAR(100)`. `@Email` no limita la longitud total (solo la parte local y cada trozo del dominio), así que un email de formato válido y más largo llegaba a la base de datos y respondía un **409 engañoso**. Además, `UserService.normalizeEmail` vuelve a medir el email **tras pasarlo a minúsculas**, porque puede crecer (la `İ` se convierte en dos caracteres; el mismo problema que con los géneros, capítulo 14.5): mismo 400 y mismo mensaje. En el login el tope no deja fuera a nadie (ninguna cuenta puede tener un email más largo que su columna) y evita que un email enorme llegue al servicio y a los contadores de intentos en memoria.

**URLs de portada y vídeo (`validation/HttpsUrl` + `HttpsUrlValidator`).** Antes se usaba `@URL` de Hibernate Validator, que acepta cualquier esquema (`http:`, `file:`, `ftp:`, `jar:`…), y no había límite de longitud: una URL de más de 500 caracteres llegaba a la columna `VARCHAR(500)` y el cliente recibía un **409 engañoso**. Ahora:

- Una URL vale si solo tiene **caracteres ASCII visibles** (sin espacios; lo demás va codificado con `%XX`), empieza exactamente por **`https://`** (en minúsculas: `HTTPS://` se rechaza en lugar de normalizarse, porque un validador no debe cambiar el valor), **tiene host** y **no lleva credenciales** (`https://usuario:clave@host`). Se analiza con `java.net.URI`, no con una expresión regular.
- Solo en `imageUrl` (`allowLocalCovers = true`) vale también una **portada propia** `/covers/<archivo>`, con el archivo de la forma `[A-Za-z0-9][A-Za-z0-9._-]*` (sin subcarpetas, sin `..`, sin `?` ni `%`). Es como se sirven las de `frontend/public/covers`. Antes no pasaban `@URL`, así que `docs/portadas-locales.sql` no se podía reproducir por la API; ahora sí.
- **Un solo mensaje por campo:** `@HttpsUrl` no evalúa lo que ya rechazan `@NotBlank` (vacío) ni `@Size` (si es demasiado larga, manda el mensaje de longitud). Los mensajes y el máximo son constantes de `MovieRequest`, y el frontend usa exactamente los mismos.
- **El vídeo es opcional** (desde la `V6`, en películas y episodios: StreamBox no aloja vídeos): `videoUrl` ya no lleva `@NotBlank`. Ausente, `null`, vacío o en blanco significa «sin vídeo»: los validadores dejan pasar el texto en blanco y el mapper (`MovieMapper`, `EpisodeMapper`) lo guarda como `null`, así que «no tiene» tiene una sola representación y la respuesta trae `"videoUrl": null`. Si viene con contenido, se valida igual que antes.
- ¿Por qué validar en el servidor si el frontend ya filtra `videoUrl` con `getSafeVideoUrl`? Porque la API la pueden usar otros clientes y no debe depender de que cada uno se proteja. Además, `https` encaja con la CSP prevista (`img-src 'self' data: https:`).
- Consecuencia práctica: una película antigua con una URL `http://` no se puede guardar desde el panel hasta corregir la URL (el formulario muestra el error junto al campo). El servidor nunca descarga estas URLs, así que no hay riesgo de peticiones internas (SSRF).

**Tráiler (`validation/YouTubeUrl` + `YouTubeUrlValidator` + `YouTubeUrls`).** Películas (`MovieRequest.trailerUrl`) y series (`SeriesRequest.trailerUrl`) tienen un tráiler opcional que el frontend **incrusta** en un `<iframe>` de `youtube-nocookie.com`. Por eso no basta con `@HttpsUrl` (cualquier URL https): solo se aceptan unas pocas formas de enlace de YouTube, y se **guardan normalizadas**:

- Formas aceptadas (siempre `https://` en minúsculas y el host exacto, en minúsculas): `https://www.youtube.com/watch?v=<id>` (también `m.youtube.com` y `youtube.com`; el resto de parámetros se ignora, pero tiene que haber **un único** `v`), `https://youtu.be/<id>`, `https://www.youtube.com/embed/<id>` y `https://www.youtube-nocookie.com/embed/<id>` (estas tres con parámetros opcionales). `<id>` son exactamente 11 caracteres de `[A-Za-z0-9_-]`.
- Rechazadas: `http:`, `HTTPS:`, `javascript:`, otros hosts y los parecidos (`youtube.com.evil.com`, `evilyoutube.com`, `music.youtube.com`), el host en mayúsculas (el frontend compara igual; las dos validaciones deben coincidir), credenciales (`usuario@`, incluido el truco `https://www.youtube.com@evil.com/...`), cualquier puerto (también `:443`), fragmentos (`#`), espacios, caracteres de control o no ASCII, ids de 10 o 12 caracteres o con `%`, y rutas con algo más (`/watch/`, `/embed/<id>/x`, `/shorts/<id>`).
- **Un único análisis para validar y normalizar.** `YouTubeUrls.videoId(...)` analiza el enlace con `java.net.URI` (no con una regex sobre toda la URL): exige que la autoridad en bruto sea exactamente el host (eso descarta credenciales y puertos de una vez), compara el host exacto con una lista y solo usa una regex para el id. El validador (`isValid`) y el normalizador (`normalize`, que devuelve `https://www.youtube.com/watch?v=<id>`) usan ese mismo método, así que **todo lo que la API acepta se puede normalizar y todo lo normalizado cumple los `CHECK`** `ck_movies_trailer_url` / `ck_series_trailer_url` de la `V6`. Si el servicio guardara el enlace tal cual, un `youtu.be/<id>` válido para la API acabaría en un error de integridad. Lo prueba `TrailerUrlIntegrationTest` (H2) y `PostgresTrailerUrlApiIntegrationTest` (PostgreSQL real) guardando **cada** forma aceptada (el catálogo de casos está en `YouTubeUrlSamples`, compartido con `YouTubeUrlsTest`).
- La normalización la hacen los mappers (`MovieMapper`/`SeriesMapper.copyFields`), dentro de la transacción del servicio. Vacío o en blanco = sin tráiler (`null`). Si alguien llamara al servicio sin validar, `normalize` lanza `IllegalArgumentException` (un error de programación, mejor que llegar al `CHECK`).
- Mensajes (contrato con el frontend, `frontend/src/lib/youtube.ts`): «El tráiler debe ser un enlace de un vídeo de YouTube» y, con más de 500 caracteres, «La URL del tráiler no puede superar los 500 caracteres» (el validador no opina por encima de `maxLength`, como `@HttpsUrl`).
- **`PUT` sin tráiler o sin vídeo los borra.** El `PUT` sustituye el recurso completo: un campo que no llega queda a `null`, como cualquier otro. El panel siempre reenvía los valores que quiere conservar.
- En las respuestas (`MovieResponse`, `SeriesResponse`, `SeriesDetailResponse`; también las de `/api/admin/series`, la búsqueda y «Mi lista») `trailerUrl` siempre está presente: la forma normalizada o `null`. `videoUrl` y `subtitlesUrl` de `MovieResponse` y `EpisodeResponse` pueden ser `null` (los subtítulos, §15 ter.5). En el OpenAPI (3.1) estos campos tienen el tipo `["string", "null"]`. No cambia el coste de ningún listado: `trailer_url` es una columna más de la misma fila.

**Géneros por título:** `genreIds` admite entre 1 y 20 géneros, en películas y en series (`MovieRequest.MAX_GENRES`). Sin tope, la lista acaba en un `IN (...)` sin límite dentro de `findAllById`; PostgreSQL admite como mucho 32 767 parámetros.

**Caracteres de control (`validation/ControlCharacters`).** El título y la sinopsis de películas, series y episodios, y el `title` de `/api/users/me/favorites/by-title`, se validan con `@Pattern` contra los caracteres de control (categoría Unicode `Cc`: U+0000–U+001F, U+007F y U+0080–U+009F). *Por qué (auditoría de octubre de 2026):* PostgreSQL no admite el **NUL** (U+0000) en un texto; el `INSERT` (o la consulta de `by-title`) fallaba con `SQLSTATE 22021`, Spring lo convertía en una `DataIntegrityViolationException` y la API respondía un **409 «conflicto con datos existentes»**, que es falso: es un dato de entrada incorrecto y debe ser un 400 que diga qué campo falla. H2 sí guarda el NUL, así que la suite normal no lo veía (lo prueba `PostgresControlCharactersIntegrationTest`).

- **Títulos y `by-title`** (`ControlCharacters.SINGLE_LINE_TEXT`, `[^\p{Cc}]*`, la misma expresión que las búsquedas de `TitleSearchParameter`): ningún carácter de control, tampoco el tabulador ni los saltos de línea; el campo es de una sola línea. Mensaje: «El título no puede contener caracteres de control».
- **Sinopsis** (`ControlCharacters.MULTILINE_TEXT`, `[\t\n\r[^\p{Cc}]]*`, la unión de esos tres caracteres con todo lo que no es de control): **se admiten el tabulador y los saltos de línea** (`\n`, `\r\n`) y se rechaza el resto. La sinopsis se escribe en un `<textarea>` del panel, donde Intro mete un salto de línea y un texto pegado puede traer `\r\n` o tabuladores; PostgreSQL los admite y las sinopsis ya guardadas con saltos deben poder reenviarse en un `PUT`. Mensajes: «La sinopsis contiene caracteres de control no permitidos» (películas) y «La descripción contiene caracteres de control no permitidos» (series y episodios). No dicen «no puede contener caracteres de control» porque sería falso: los saltos de línea también lo son.
- Los caracteres de formato invisibles (`Cf`, como U+200B) no son de control y siguen permitidos.
- Tests: `ControlCharactersValidationIntegrationTest` (H2) y `PostgresControlCharactersIntegrationTest` (PostgreSQL real: el motor rechaza el NUL con `22021` y la API responde 400 sin llegar a la base de datos).

**Decimales en campos enteros:** un número con decimales en un campo entero del JSON (`"duration": 100.5`, `"seasonNumber": 1.5`, incluso `100.0`) responde 400 `MALFORMED_REQUEST` en lugar de truncarse en silencio. Jackson trae esa conversión activada por defecto y se desactiva con `spring.jackson.deserialization.accept-float-as-int=false` en `application.properties`. Se aplica al `JsonMapper` de Jackson 3, con el que Spring Boot 4 lee los cuerpos. Es el mismo que usa `SecurityErrorResponseWriter` para escribir los 401/403 de los filtros (lo recibe por constructor): desde el 2026-11-30 **el código no usa Jackson 2** (solo las anotaciones `com.fasterxml.jackson.annotation`, que Jackson 3 conserva). Antes ese escritor y los tests usaban Jackson 2, que no estaba declarado: llegaba como transitiva de springdoc y de `jjwt-jackson`, y la subida a springdoc 3.2.1 rompió la compilación (PR #43 de Dependabot). Una consecuencia visible: los errores de los filtros salen ahora con las claves en orden alfabético, como los de `GlobalExceptionHandler` (en JSON el orden no tiene significado). Lo más grave era `"genreIds": [5.5]`, que asignaba **otro género** (el 5). Los parámetros de consulta (`?page=1`) no se ven afectados, porque los convierte Spring. Tests: `JsonIntegerCoercionIntegrationTest`.

**Cada campo acepta solo su tipo JSON (sin conversión de escalares).** Jackson también convertía por defecto entre escalares: `"password": 123456789012.5` (un número) creaba la cuenta con la contraseña `"123456789012.5"`, `"title": true` una película titulada «true» y `"duration": "90"` se leía como 90. El cliente mandaba una cosa y se guardaba otra, y la validación se aplicaba a un texto que nadie escribió. `config/StrictJsonScalarsConfig` (un `JsonMapperBuilderCustomizer`, porque `spring.jackson.*` no configura coerciones) hace dos cosas, y hacen falta las dos:

- desactiva `MapperFeature.ALLOW_COERCION_OF_SCALARS`, que cubre los destinos numéricos y booleanos (texto → número, número → booleano);
- pone a `Fail` la coerción del tipo lógico `Textual` desde `Integer`, `Float` y `Boolean`. `ALLOW_COERCION_OF_SCALARS` **no** cubre el texto: Jackson no considera `String` un escalar «convertible» para esa característica, así que sin este ajuste `"password": 123` seguía entrando.

El resultado es un 400 `MALFORMED_REQUEST` con el mensaje genérico (sin detalles del parser), como un JSON mal formado. El frontend no se ve afectado: envía cada campo con su tipo (`lib/types.ts`; los números del formulario se convierten con `Number(...)` antes de enviar). Los campos `Object` y `JsonNode` de `UpdateProfileRequest` siguen aceptando cualquier valor (no hay nada que convertir: los valida Bean Validation) y los parámetros de consulta no pasan por Jackson. Tests: `InputValidationHardeningIntegrationTest`.

**Editar el perfil (`PATCH /api/users/me`, `UpdateProfileRequest`).** Cambia el nombre de usuario, el icono de perfil (avatar) o los dos; el id sale **del token** (12.3), nunca del cuerpo ni de la URL. Cada campo es opcional y **ausente = no cambia**:

| Lo que llega | `username` | `avatar` |
| :--- | :--- | :--- |
| Campo ausente | No cambia | No cambia |
| `null` | No cambia (el nombre no se puede «borrar»: equivale a omitirlo) | Quita el avatar: la interfaz vuelve a la inicial |
| Valor válido | 3–50 caracteres tras normalizarlo; 409 `USER_ALREADY_EXISTS` si es de otra cuenta | Una de las 12 claves de `validation/Avatar` (`rocket`, `ghost`, `cat`, `dog`, `star`, `flame`, `leaf`, `moon`, `sun`, `zap`, `music`, `crown`), exacta |
| Otra cosa | 400 con `validationErrors.username` (longitud) | 400 `VALIDATION_ERROR` con `validationErrors.avatar` = «Elige uno de los avatares disponibles»: otro texto (también `unicornio`, que tiene forma de clave), mayúsculas (`Cat`), espacios (` cat`), `""`, un número, un booleano, un objeto o un array |

- **Por qué `avatar` es un `JsonNode` y no un `String`.** Hay tres casos que distinguir (ausente, `null`, clave) y con un `String` Jackson entrega `null` en los dos primeros. Con `JsonNode`, en el constructor de un `record` el campo ausente llega como `null` de Java y el `null` JSON como `NullNode`. Además, así un número o un objeto llegan a la validación y reciben el mismo 400 con su mensaje por campo; con `String`, `StrictJsonScalarsConfig` los rechazaría antes con un `MALFORMED_REQUEST` genérico. El `JsonNode` no sale del DTO: el servicio usa `avatarSent()` y `avatarKey()` (sin prefijo `get`/`is` para que Jackson y OpenAPI no los tomen por propiedades). Lo valida `validation/AvatarChoice` + `AvatarChoiceValidator`.
- **La lista blanca está en un solo sitio, `validation/Avatar`** (un `enum` con la clave de cada avatar), y **no en la base de datos**: el `CHECK` `ck_users_avatar` de la `V7` solo exige el formato (1–32 caracteres de `[a-z0-9-]`), para que añadir un avatar no exija una migración (5.4). Añadir uno = una constante en `Avatar` y su icono en `frontend/src/lib/avatars.ts`. Quitar uno no rompe a quien lo tenga: `UserResponse.avatar` lo sigue devolviendo y el frontend pinta la inicial. La documentación OpenAPI tampoco copia la lista: `config/AvatarOpenApiCustomizer` publica `enum` con las claves de `Avatar` y `null`, y `type: [string, null]`.
- **Cuerpo sin cambios.** Si no viene ni `username` ni `avatar` (`{}`, `{"username": null}` o un campo mal escrito como `"avatr"`, que se ignora), 400 con `validationErrors.username` = «Indica al menos un cambio: el nombre de usuario o el icono de perfil» (`UpdateProfileRequest.NO_CHANGES_MESSAGE`): un 200 sin hacer nada haría creer al cliente que su cambio se guardó. Antes decía «El nombre de usuario es obligatorio», que es falso desde que basta con mandar el avatar (incidencia de QA de octubre de 2026). Va en `validationErrors.username` y no en el `message` porque en toda la API el `message` de un `VALIDATION_ERROR` es fijo y lo concreto va por campo; el nombre es el primer campo del formulario. El frontend nunca envía un cuerpo vacío.
- **Carrera con un cambio de contraseña.** El servicio lee la cuenta sin bloquearla; si entre esa lectura y su `UPDATE` se confirma un `PUT /api/users/me/password`, el `UPDATE` del perfil no lo deshace porque solo escribe `username` y `avatar` (`@DynamicUpdate`, capítulo 6.1).
- `email`, `role` y `password` siguen dando 400 (campos `Object` con `@Null`); una petición inválida no cambia **nada**, tampoco el campo válido que la acompañe. Si nada cambia de verdad (mismo nombre y mismo avatar), 200 sin escribir.
- **`avatar` sale siempre** (en `UserResponse` y en `CurrentUserResponse`), también como `null`, en `GET /api/users/me`, en la respuesta del `PATCH` (el usuario completo, que el frontend usa para actualizar la sesión sin volver a pedir `/users/me`), en `GET /api/users` y en el registro. En el OpenAPI es `["string", "null"]` sin lista: el cliente debe tratarlo como texto.
- Tests: `UserAvatarIntegrationTest` (cada caso de la tabla, cada clave de la lista y el OpenAPI), `UserProfileUpdateIntegrationTest` (el nombre), `AvatarTest`, `UserMapperTest`, `UserServiceTest`, `AvatarOpenApiCustomizerTest` y `PostgresUserAvatarIntegrationTest` (cada clave pasa el `CHECK` en PostgreSQL real, y vuelta a `NULL`).

**Los cuerpos solo se leen en JSON.** Spring MVC elige con qué «conversor» leer un `@RequestBody` según el `Content-Type`, y registra automáticamente los de cualquier formato cuya librería esté en el *classpath*. springdoc trae `jackson-dataformat-yaml`, así que **toda la API aceptaba también YAML** sin que nadie lo hubiera pedido: entrada del cliente analizada por SnakeYAML, sin necesidad, y además un `login` en YAML se saltaba el arreglo de NV-A (capítulo 11). `config/JsonOnlyMessageConvertersConfig` quita los conversores YAML con `configureMessageConverters(HttpMessageConverters.ServerBuilder)` (la API de Spring Framework 7; la de la `List` está obsoleta). Los reconoce por los tipos que anuncian (subtipo `yaml`, `x-yaml` o `*+yaml`) y no con `isCompatibleWith`, porque los conversores genéricos anuncian `*/*` y se quitarían por error. Resultado: un cuerpo YAML recibe 415 `UNSUPPORTED_MEDIA_TYPE`, pedir la respuesta con `Accept: application/yaml` da 406, y `/v3/api-docs.yaml` sigue funcionando (springdoc genera el YAML él mismo y lo devuelve como `byte[]`). `JsonOnlyRequestBodyIntegrationTest` falla si cualquier `@RequestBody` de la API se puede leer desde un tipo que no sea JSON, por ejemplo si mañana una dependencia trae un conversor XML o CBOR.

**Sin multipart.** La API no tiene ninguna subida de archivos (las portadas son URLs), así que `spring.servlet.multipart.enabled=false`. Con el valor por defecto de Spring Boot, `DispatcherServlet` analizaba cualquier `multipart/form-data` (hasta 10 MB, con ficheros temporales en disco) **antes** de descubrir que el endpoint no lo acepta, también en las rutas públicas (login, registro, logout, `/actuator/health`). Ahora el cuerpo ni se lee: login y registro responden 415 (lo prueba `MultipartDisabledTomcatIntegrationTest` contra Tomcat real con un archivo de más de 1 MB, que daría 413 si se analizara). Si algún día hay subidas (p. ej. portadas a MinIO o S3), hay que reactivarlo con límites bajos y solo para esa ruta (`resolve-lazily=true`), no para toda la API.

**Sin `FormContentFilter`.** Spring Boot registra por defecto un filtro que, en `PUT`, `PATCH` y `DELETE` con `application/x-www-form-urlencoded`, lee el cuerpo entero (sin límite y **antes de la autenticación**) para exponerlo como parámetros. Un anónimo podía obligar al servidor a leer 20 MB en cualquier ruta. La API no usa formularios, así que `spring.mvc.formcontent.filter.enabled=false` (`FormContentFilterDisabledTomcatIntegrationTest`). Los `POST` con formulario los sigue leyendo Tomcat, con su límite `maxPostSize`, que ahora es el mismo que el del cuerpo (`server.tomcat.max-http-form-post-size=${streambox.http.max-request-body}`).

**Tamaño máximo del cuerpo: 64 KB** (desde el 2026-11-08, BAJA-2). Jackson lee el cuerpo entero antes de validar nada, y no había ningún tope: en Docker lo frenaba el 1 MB por defecto de nginx, pero contra el backend directo un anónimo podía mandar cuerpos enormes al login o al registro (memoria y CPU a coste cero). `security/body/RequestBodySizeLimitFilter` responde **413 `PAYLOAD_TOO_LARGE`** en JSON («El cuerpo de la petición es demasiado grande») por encima de `streambox.http.max-request-body` (64 KB; variable `STREAMBOX_HTTP_MAX_REQUEST_BODY`, validada entre más de 0 y 10 MB). Dos casos: con `Content-Length` mayor, rechaza sin leer; sin él (*chunked*), envuelve el `InputStream` y el `getReader()` y corta al leer el byte límite+1, y `GlobalExceptionHandler` reconoce esa causa dentro de la `HttpMessageNotReadableException` de Jackson para responder 413 y no 400. Va en la cadena de Spring Security justo tras `HeaderWriterFilter` (así el 413 lleva las cabeceras de seguridad) y antes del límite por IP, del filtro JWT y de MVC: un 413 por `Content-Length` no gasta el límite por IP ni toca la base de datos. Aplica a todas las rutas (solo la API lee cuerpos, y sin comparar rutas no se puede esquivar con una ruta codificada). **Por qué 64 KB:** el cuerpo legítimo más grande es `MovieRequest` (título 150 + sinopsis 1000 + 3 URLs de 500 + 20 géneros): ~8,5 KB con texto multibyte y ~16,5 KB en el peor caso, todo escapado `\uXXXX`. nginx aplica el mismo límite (`client_max_body_size 64k`) y su 413 en `/api/` también sale en JSON (4.6). Tests: `RequestBodySizeLimitFilterTest` y `RequestBodySizeLimitTomcatIntegrationTest` (Tomcat real: el límite exacto pasa y un byte más da 413, con y sin `Content-Length`; JSON pida lo que pida el `Accept`; cabeceras de seguridad; cuerpos enormes en el login que no llegan al servicio ni gastan el límite por IP). **Formularios:** un `POST application/x-www-form-urlencoded` lo analiza Tomcat por dentro (`getParameterMap()`, al reconstruir Spring el cuerpo), fuera del flujo vigilado; uno de más de 64 KB por trozos, mal codificado (`%zz`) o con más de 1000 parámetros daba **500 con traza `ERROR`**, provocable por cualquiera sin token. `GlobalExceptionHandler.handleUnparseableRequestParameters` traduce el `InvalidParameterException` de Tomcat a 413 `PAYLOAD_TOO_LARGE` (si su código es 413) o 400 `MALFORMED_REQUEST`, en `DEBUG` y sin traza.

Los parámetros de la URL también se validan (`@Min`/`@Max` en `page` y `size`). Para eso el controlador lleva `@Validated` en la clase. Si un parámetro no tiene el tipo correcto (`page=abc`), Spring lanza una excepción de conversión que el manejador de errores convierte en 400.

Los límites coinciden con los de la base de datos (`VARCHAR(150)`, `CHECK release_year ...`), así que el usuario recibe un mensaje claro en vez de un error de base de datos.

### 13.4 DTOs y mappers

**¿Por qué no devolver directamente las entidades?**

1. **Seguridad**: `User` lleva la contraseña cifrada. `UserResponse` no.
2. **Estabilidad**: el contrato de la API no cambia cada vez que cambia una tabla.
3. **Rendimiento y errores**: serializar una entidad con relaciones `LAZY` provocaría consultas inesperadas o `LazyInitializationException`.

Los DTOs de salida son `record` (inmutables): `MovieResponse`, `GenreResponse`, `UserResponse`, `CurrentUserResponse` (la propia cuenta en `/api/users/me`: `UserResponse` más los datos que solo ve el usuario, §14.9), `MoviePageResponse`.

Los **mappers** (`…/mapper`) son clases `final` con métodos estáticos que copian campos:

- `MovieMapper.toResponse(movie)` convierte la entidad en DTO y **ordena los géneros por nombre**, para que el JSON sea siempre igual.
- `MovieMapper.toEntity` / `updateEntity` copian los campos de un `MovieRequest` a la entidad. Los géneros no: los resuelve el servicio, porque requieren consultar la base de datos.

Se escriben a mano en vez de usar MapStruct (una librería que los genera): son pocos y así se ve exactamente qué se copia.

`MoviePageResponse.from(page)` convierte el `Page` de Spring en un JSON propio, estable y sencillo (`content`, `page`, `size`, `totalElements`, `totalPages`, `hasNext`, `hasPrevious`). El `Page` de Spring tiene un formato interno que cambia entre versiones.

---

## 14. Catálogo: paginación, orden y búsqueda

### 14.1 Paginación

`GET /api/movies?page=0&size=20&sort=createdAt&direction=desc`

| Parámetro | Por defecto | Reglas |
| :--- | :--- | :--- |
| `page` | 0 | ≥ 0 (la primera página es la 0) |
| `size` | 10 | Entre 1 y 100 |
| `sort` | `title` | Solo `id`, `title`, `releaseYear`, `duration`, `createdAt` |
| `direction` | `asc` | `asc` o `desc`, sin distinguir mayúsculas |

`PageableFactory.build` (la usan `MovieController` y `SeriesController`) construye el `Pageable` y hace tres comprobaciones:

1. **Lista blanca de `sort`.** Si el cliente pudiera ordenar por cualquier campo, podría ordenar por `genres` (una relación, que rompe la consulta) o tantear la estructura interna de la entidad. Cualquier otro valor da 400.
2. **Dirección.** `parseDirection` se escribió a mano porque el método de Spring (`Sort.Direction.fromString`) lanzaría un mensaje en inglés del framework, que no debe llegar al cliente.
3. **Desplazamiento máximo.** Spring Data calcula el desplazamiento (`page × size`) como `int`. Si no cabe (por ejemplo `page=21474837&size=100`), lanzaría un error interno: un 500 provocado por el cliente. `requireOffsetWithinIntRange` lo detecta antes y devuelve 400.

### 14.2 El desempate por `id`

```java
Sort ordering = Sort.by(order, sort);
if (!"id".equals(sort)) ordering = ordering.and(Sort.by(order, "id"));
```

Si se ordena por `releaseYear` y diez películas son de 2024, la base de datos puede devolverlas **en cualquier orden** entre ellas, y ese orden puede cambiar entre la consulta de la página 0 y la de la página 1. Resultado: una película sale en dos páginas y otra en ninguna. Añadir `id` como segundo criterio hace el orden **determinista**.

El desempate sigue la **misma dirección** que el campo principal: con `direction=desc`, las películas con la misma fecha también van de la más nueva (id mayor) a la más antigua.

### 14.3 Búsqueda con filtros opcionales

`GET /api/movies/search?title=dune&genreId=2&releaseYear=2024` (todos opcionales, más los de paginación).

`MovieService.searchMovies` construye una lista de condiciones **solo con los filtros indicados** y las combina con `AND`:

```java
List<Specification<Movie>> filters = new ArrayList<>();
if (title != null && !title.isBlank()) filters.add(MovieSpecification.hasTitle(title));
if (genreId != null)                    filters.add(MovieSpecification.hasGenre(genreId));
if (releaseYear != null)                filters.add(MovieSpecification.hasReleaseYear(releaseYear));
return movieRepository.findAll(Specification.allOf(filters), pageable).map(MovieMapper::toResponse);
```

Sin ningún filtro, `allOf` de una lista vacía no filtra nada y devuelve todo el catálogo paginado.

Las tres condiciones están en `…/specification/MovieSpecification.java`:

**`hasTitle`: «contiene», sin distinguir mayúsculas ni acentos** (`specification/TitleSearch`; ADR 0013)

```sql
streambox_unaccent(lower(title)) like '%' || <texto normalizado y escapado> || '%' escape ''
```

- **Sin acentos.** `streambox_unaccent` es una función propia (migración `V5`): en PostgreSQL envuelve la extensión `unaccent` (instalada en el esquema `extensions`) y es `IMMUTABLE`, porque un índice sobre una expresión lo exige y `unaccent` no lo es; en H2 es un alias a Java (`java.text.Normalizer`). «manana» encuentra «Mañana», «nono» encuentra «Ñoño», «strasse» encuentra «Straße».
- **Con índice.** En PostgreSQL hay un índice **GIN de trigramas** (`pg_trgm`) sobre `streambox_unaccent(lower(title))` en `movies` y `series`: un `LIKE '%x%'` normal no puede usar un índice B-tree, este sí (desde 3 letras).
- **Comodines escapados, después de normalizar.** En `LIKE`, `%` es «cualquier texto» y `_` «cualquier carácter»: si el usuario busca `100%`, sin escapar encontraría todo lo que empiece por «100». Se escapan en SQL **después** de quitar acentos, porque `unaccent` convierte los comodines de ancho completo (`％ ＿ ＼`) en los normales; en el orden contrario, buscar `＿` devolvía todo el catálogo (hay test).
- **`lower()` en los dos lados, en la base de datos.** Java y PostgreSQL no convierten igual algunas letras (`İ` turca, la sigma griega final); los tests contra PostgreSQL lo descubrieron (H2 lo ocultaba). Ahora lo hace el mismo motor.
- **El texto va como parámetro enlazado** (`HibernateCriteriaBuilder.value(texto)`), nunca como literal dentro del SQL. Con el literal (como hacía `LikePatterns`), un carácter nulo (`?title=a%00b`) llegaba dentro del mensaje del protocolo, PostgreSQL lo rechazaba y la conexión del pool quedaba rota en cada petición. Con el parámetro, el mismo nulo es un error de datos que deja la conexión sana (y ni llega: ver abajo). Los tests de `O'Brien` y `'; DROP TABLE` siguen pasando.
- **La clave no puede quedar vacía:** un texto de solo acentos sueltos (`́`) no está «en blanco», pero `streambox_unaccent` lo deja en `''` y el patrón sería `LIKE '%%'` (todo el catálogo). Se exige en la base de datos `length(clave) > 0`.
- **Validación del parámetro:** `title` admite como mucho 150 caracteres (el título más largo posible) y ningún carácter de control (tabulador, saltos de línea, nulo): si no, 400 `VALIDATION_ERROR` (`controller/TitleSearchParameter`). El frontend limita el campo y limpia esos caracteres antes de enviar.

**Tolerancia a erratas** (solo PostgreSQL). Si la búsqueda exacta **no encuentra nada** y tiene **5 letras o más**, `service/TypoTolerantTitleSearch` repite la búsqueda con los mismos filtros y `hasSimilarTitle`: `streambox_word_similarity(búsqueda, título) ≥ 0.4` (de `pg_trgm`). Así «interstelar» encuentra «Interstellar» y «matirx», «The Matrix». La respuesta lleva `approximate: true` y los resultados van **ordenados por parecido**, ignorando el `sort` pedido. Por qué así:

- **Solo si la exacta no da nada:** sumarla siempre traería ruido («matrix» bien escrito traería «Matilda»).
- **Umbral 0,4 y no el 0,6 por defecto:** con 0,6, «matirx» no encontraría «Matrix».
- **Mínimo de 5 letras:** con menos, «amro» se parece igual a «Amor», «Amadeus» y «Amélie».
- **En H2 no hay tolerancia** (la función devuelve 0): imitar `pg_trgm` en Java podría aprobar en los tests resultados que PostgreSQL no da. Se prueba contra PostgreSQL real (`PostgresTitleSearchIntegrationTest`, `PostgresTypoTolerantSearchIntegrationTest`).
- **Límite asumido:** recorre la tabla (no usa el índice), y por cómo funcionan los trigramas «matirx» también se parece a «Matilda». Si el catálogo creciera mucho, los operadores indexables `<%` serían el siguiente paso (ADR 0013).

**`hasGenre`: con `EXISTS`, no con `JOIN`**

```sql
where exists (select m2.id from movies m2 join movie_genres ... where m2.id = m.id and g.id = ?)
```

Un `JOIN` directo multiplicaría las filas de una película que tenga varios géneros y obligaría a usar `DISTINCT`, que complica la paginación. La subconsulta `EXISTS` solo pregunta «¿tiene este género?» sin alterar las filas de la consulta principal.

**`hasReleaseYear`**: igualdad simple (`release_year = ?`), apoyada en su índice.

### 14.4 Alta, edición y borrado de películas (admin)

- **Alta y edición** resuelven los géneros con `resolveGenres`: carga todos los ids pedidos con **una sola consulta** (`findAllById`). Si falta alguno, responde 404 indicando el de menor id. (Antes se hacía una consulta por género: otro caso de N+1.)
- **Edición** no llama a `save()`: la entidad está gestionada dentro de la transacción (capítulo 8). Pero sí fuerza la escritura con `flush()` dentro del servicio, y el alta también tras el `save()`, por la carrera del punto siguiente.
- **Un género borrado a medio guardar.** `resolveGenres` comprueba que los géneros existen, pero otro administrador puede borrar uno antes del `INSERT` en `movie_genres` y salta la clave foránea `fk_movie_genres_genre`. `MovieService.writeTranslatingGenreRace` (y su gemelo en `SeriesService`, con `fk_series_genres_genre`) la traduce al mismo **404 de género** que la comprobación previa («Alguno de los géneros indicados ya no existe»; no dice cuál porque tras el error la transacción ya no admite consultas). Sin el `flush` explícito, el `INSERT` de los géneros se haría al confirmar la transacción, ya fuera del servicio, y no se podría traducir. Antes esa violación acababa en el 409 genérico; con el manejador actual sería un 500. Cualquier otra violación se relanza (500 y log). Tests: `CatalogGenreRaceTest` (unitario) e `IntegrityViolationTranslationIntegrationTest` (H2, con la violación real).
- **Borrado** primero quita la película de todas las listas de favoritos (`deleteFromAllFavorites`, necesario en bases antiguas sin cascada) y después la borra. Las filas de `movie_genres` desaparecen por el `ON DELETE CASCADE`.

### 14.5 Géneros

Los administradores pueden crear (`POST`), renombrar (`PUT /api/genres/{id}`) y borrar (`DELETE /api/genres/{id}`) géneros. Alta y edición reciben el mismo DTO, `record GenreRequest(String name)`.

**Normalización del nombre** (`GenreService.normalizeAndValidateName`, un único método que comparten alta y edición):

1. Se recortan los extremos, incluidos los separadores y caracteres invisibles de Unicode (`\p{Z}`, `\p{Cc}`, `\p{Cf}`). `String.trim()` y `strip()` no bastan: ninguno quita el espacio duro (U+00A0), y con él se podía crear un género de nombre invisible.
2. Los espacios interiores repetidos se reducen a uno, para que `Ciencia  ficción` no sea un género distinto de `Ciencia ficción`.
3. Primera letra en mayúscula y el resto en minúscula (`Locale.ROOT`), para que `ACCION` y `accion` no sean dos géneros.
4. **Se vuelve a comprobar la longitud (2 a 50) sobre el resultado.** Bean Validation (`@NotBlank`, `@Size` en `GenreRequest`) valida el texto *tal como llega*, antes de normalizarlo. Sin esta segunda comprobación, `" a"` pasaba la validación y se guardaba como `"A"` (1 carácter), y un nombre que *crece* al pasarlo a minúsculas (`"İ"` se convierte en dos caracteres) no cabía en `VARCHAR(50)` y acababa en un 409 engañoso. Si no cumple, se lanza `InvalidParameterException` → 400 `VALIDATION_ERROR`, con el mismo mensaje que `@Size` (constantes compartidas en `GenreRequest`). Ocurre antes de tocar la base de datos.

**Duplicados.** El servicio comprueba antes de guardar con `existsByNameIgnoreCase` (o `...AndIdNot` al renombrar, para que renombrar un género a su propio nombre sea un 200). Ignora mayúsculas porque la restricción `UNIQUE` sí las distingue y podría haber filas antiguas como «Ciencia Ficción». La restricción queda como respaldo ante dos altas simultáneas: si salta (SQLSTATE `23505`), se traduce al mismo 409 `GENRE_ALREADY_EXISTS`. Se usa `saveAndFlush` para que el error salte dentro del servicio y se pueda traducir.

**Borrado.** Si alguna película usa el género, se responde 409 `GENRE_IN_USE` con el recuento («lo usan 3 películas»; `MovieRepository.countByGenres_Id`, un `COUNT` que no carga películas). ¿Por qué no borrar y ya? La clave foránea `movie_genres.genre_id` **no** tiene `ON DELETE CASCADE` a propósito, y toda película debe tener al menos un género: borrar en cascada podría dejar películas sin ninguno. La base de datos respalda la regla: si alguien asigna el género justo entre la comprobación y el borrado, la FK salta en el `flush` y cualquier `DataIntegrityViolationException` en ese punto se traduce también a `GENRE_IN_USE`, esta vez sin cifra (tras un `flush` fallido la transacción ya no admite más consultas). El otro lado de la carrera (el género se borra mientras alguien guarda una película o serie que lo usa) lo traducen `MovieService` y `SeriesService` (capítulo 14.4). `SqlStates` es el ayudante que saca de la cadena de causas el `SQLSTATE` (`find`) y el nombre de la restricción (`constraintName`, recortado al identificador porque en H2 el texto sigue con los valores de la fila); lo usan `GenreService` (solo para la unicidad, `23505`), `FavoriteService`, `SeriesFavoriteService`, `EpisodeService`, `UserService`, `MovieService`, `SeriesService` y, para el log, `GlobalExceptionHandler`.

### 14.6 Películas similares (la consulta)

Primera versión, sin IA: dada una película, las que **comparten más géneros** con ella. Viven en `MovieRepository` dos métodos que el servicio usa uno detrás de otro:

```java
List<Long>  findSimilarMovieIds(Long movieId, int limit);       // ids ya ordenados
List<Movie> findAllWithGenresByIdIn(Collection<Long> ids);       // películas + géneros, SIN orden
```

**El criterio.** Son candidatas las películas con al menos un género en común, excluida la propia. Orden total y determinista: (1) géneros en común, de más a menos; (2) distancia en años `ABS(año candidata − año origen)`, de menos a más; (3) `created_at` más reciente primero; (4) `id` ascendente (sin él, dos películas empatadas en todo podrían cambiar de sitio entre llamadas, como en §14.2).

**La consulta de ids (SQL nativo):**

```sql
SELECT candidata.movie_id
FROM movie_genres origen
JOIN movie_genres candidata ON candidata.genre_id = origen.genre_id
                           AND candidata.movie_id <> origen.movie_id
JOIN movies pelicula_origen ON pelicula_origen.id = origen.movie_id
JOIN movies m               ON m.id = candidata.movie_id
WHERE origen.movie_id = :movieId
GROUP BY candidata.movie_id, m.release_year, m.created_at, pelicula_origen.release_year
ORDER BY COUNT(*) DESC, ABS(m.release_year - pelicula_origen.release_year), m.created_at DESC, candidata.movie_id
FETCH FIRST :limit ROWS ONLY
```

- **Auto-join de `movie_genres`.** `origen` son las filas de la película dada; `candidata`, las de otras películas con el mismo género. Cada fila del join es *un género compartido*, así que `COUNT(*)` por película es el número de géneros en común (la PK `(movie_id, genre_id)` impide contar uno dos veces). Las películas sin nada en común no llegan a aparecer: no hace falta filtrarlas.
- **Por qué nativo y no JPQL:** es una agregación sobre la tabla de unión; en JPQL habría que pasar por la entidad `Genre` y repetir la película de origen en subconsultas. En SQL se lee tal cual y su plan es el que se ha revisado.
- **Portable:** `FETCH FIRST n ROWS ONLY` es el `LIMIT` del estándar SQL y lo entienden PostgreSQL y H2 (con parámetro enlazado). Las columnas del `ORDER BY` se repiten en el `GROUP BY` porque H2 no deduce que dependen del `id`.
- **Nulos:** `release_year` y `created_at` son `NOT NULL` (también en las bases anteriores a Flyway), así que `ABS` nunca recibe un nulo.
- **Solo ids:** el `LIMIT` se aplica en la base de datos sobre películas, no sobre filas película×género (ver la nota de §8.3 sobre paginar con `JOIN FETCH`).

**La carga sin N+1.** `findAllWithGenresByIdIn` es un `select m from Movie m where m.id in :ids` con `@EntityGraph("genres")`: **una** consulta con `JOIN` a los géneros. Aquí el `JOIN FETCH` de la colección sí es seguro, porque no hay paginación (el límite, como mucho 24, ya se aplicó al elegir los ids); con la carga por lotes serían dos consultas. En total, **dos sentencias** pase lo que pase (lo cuentan los tests con las estadísticas de Hibernate). Como `IN` no garantiza orden, **el servicio reconstruye el orden** a partir de la lista de ids (un `Map<Long, Movie>`).

**Índices (`EXPLAIN ANALYZE` en PostgreSQL 16, datos sintéticos con 20 géneros):** la película de origen se localiza con la PK de `movie_genres` (empieza por `movie_id`), las candidatas con `idx_movie_genres_genre_id` y las películas por su PK (o un `Seq Scan` + `Hash Join` cuando hay muchas candidatas, que es lo barato). El orden final es un *top-N heapsort* que solo guarda las `limit` primeras. Tiempos: 0,3 ms con 200 películas, 2 ms con 5 000 y 33 ms con 100 000 (13 000 candidatas). **No hace falta ningún índice nuevo.** El coste crece con el número de películas que comparten algún género (hay que contarlas todas para saber cuáles son las mejores); si el catálogo llegara a esos tamaños, un índice `(genre_id, movie_id)` permitiría leer las candidatas solo del índice, pero la mejora real sería precalcular las similitudes.

**Tests:** los casos están una sola vez en `repository/SimilarMoviesQueryContract` (una *interfaz de test* de JUnit 5: sus métodos `default` con `@Test` se ejecutan en cada clase que la implementa) y se ejecutan en H2 (`SimilarMoviesRepositoryIntegrationTest`) y en PostgreSQL real (`postgres/PostgresSimilarMoviesIntegrationTest`). Cada caso fija los datos para que solo decida el criterio que prueba (por ejemplo, en el de `created_at` los ids crecen en sentido contrario, para que el desempate por `id` no pueda dar el resultado por casualidad).

### 14.7 Películas similares (el endpoint)

`GET /api/movies/{id}/similar?limit=12` → `MovieController.getSimilarMovies` → `MovieService.getSimilarMovies`. Lo usa la fila «Películas similares» de la página de detalle (`/peliculas/:id`).

**Contrato.**

| Caso | Respuesta |
| :--- | :--- |
| Película con similares | 200, **array** de `MovieResponse` (el mismo DTO que los listados, con sus géneros), ya ordenado según §14.6 |
| Existe pero no comparte géneros con ninguna (o no tiene) | 200 `[]` |
| No existe | 404 `RESOURCE_NOT_FOUND`, **el mismo cuerpo** que `GET /api/movies/{id}` («Película no encontrada») |
| `limit` fuera de 1..24 | 400 `VALIDATION_ERROR` con `validationErrors.limit` («El límite mínimo es 1» / «El límite máximo es 24») |
| `limit` no entero (`abc`, `1.5`, desborda `int`) | 400 `VALIDATION_ERROR` («El valor no tiene el formato esperado») |
| Sin sesión | 401 |

- **Lista y no página.** Es una fila de recomendaciones de tamaño acotado: no hay «página 2» que pedir, así que no lleva `page`/`size`/`sort` (el orden lo decide el servidor). El límite por defecto (12), el mínimo y el máximo (24) son constantes de `MovieService` (`DEFAULT_SIMILAR_LIMIT`, `MIN_SIMILAR_LIMIT`, `MAX_SIMILAR_LIMIT`) que usan también las anotaciones `@Min`/`@Max` del controlador. El máximo es bajo a propósito: la carga de géneros va en un `IN` sin paginar.
- **¿Por qué 404 y no `[]` si no existe?** Para que el cliente distinga «esa película no existe» de «no se parece a ninguna», y para que la ruta se comporte igual que el detalle.

**El servicio, en tres pasos** (todo dentro de un `@Transactional(readOnly = true)`, porque el mapeo a DTO lee los géneros):

1. `existsById(id)`: un `count` por clave primaria que no carga la película ni sus géneros. Si es falso, `MovieNotFoundException` (la misma que `getMovieById`).
2. `findSimilarMovieIds(id, limit)`: los ids ya ordenados y limitados (§14.6). Si la lista está vacía, devuelve `List.of()` **sin** lanzar la carga.
3. `findAllWithGenresByIdIn(ids)` → `Map<Long, Movie>` → se recorre la lista de ids para **reconstruir el orden** (el `IN` no lo conserva) y se mapea con `MovieMapper`. Si una película se borra entre los pasos 2 y 3, simplemente no aparece (no hay `NullPointerException`).

El servicio también rechaza un `limit` fuera de rango (`InvalidParameterException`): el controlador ya lo valida, pero ese número acaba en un `FETCH FIRST` y el servicio podría tener otros llamantes. *Defensa en profundidad.*

**Coste medido** (estadísticas de Hibernate): el servicio ejecuta **3 sentencias** con resultados (existencia + ids + películas con géneros) y **2** sin ninguna similar, sea cual sea el límite. De punta a punta, con la autenticación (que lee el usuario en cada petición), son 4 sentencias, dos más que el 404.

**Seguridad.** No hizo falta tocar `SecurityConfig`: la ruta cae en la regla de lectura del catálogo (`GET`/`HEAD` sobre `/api/movies/**`, cualquier autenticado) y cualquier otro método en la de escritura (solo `ADMIN`), así que un `POST` de un USER es 403 antes de llegar a Spring MVC.

**Tests.** `controller/SimilarMoviesIntegrationTest` (MockMvc, datos confirmados de verdad): el orden de punta a punta con los cuatro criterios a la vez, la exclusión de la propia, `[]`, el límite por defecto y explícito, los 400, el 404 idéntico al del detalle, 401/403/`HEAD` y el número de sentencias. `service/MovieServiceSimilarTest` (Mockito) fija lo que la base de datos no deja ver: que el orden sale de la lista de ids aunque la carga devuelva las películas desordenadas, que sin candidatas no se lanza la segunda consulta y que una película borrada entre medias se omite.

### 14.7 bis Series similares

`GET /api/series/{id}/similar?limit=12` → `SeriesController.getSimilarSeries` → `SeriesService.getSimilarSeries`. Lo usa la fila «Series similares» de `/series/:id`. Es el gemelo de §14.6 y §14.7, con una diferencia: **las series sin episodios son invisibles** (§15 bis), así que ni se recomiendan ni se puede pedir las similares de una.

- **La consulta** (`SeriesRepository.findSimilarSeriesIds`): el mismo *auto-join* sobre `series_genres` y el mismo orden que películas (géneros en común, cercanía del año de estreno, `created_at` descendente, `id`), más `EXISTS (SELECT 1 FROM episodes …)` sobre cada candidata. **No mira la visibilidad del origen:** eso lo decide el servicio. `EXPLAIN` en PostgreSQL (5000 series, 80 000 episodios, ~10 ms): el `EXISTS` usa `uk_episodes_series_season_episode` (empieza por `series_id`) como *semi join* y se para en el primer episodio; no hizo falta índice nuevo.
- **El servicio:** valida el límite (las mismas constantes de `MovieService`, para que las dos filas no diverjan); comprueba que el origen es visible con `episodeRepository.existsBySeriesId` (una sola consulta, como favoritos y «me gusta») y, si no, lanza la **misma** `SeriesNotFoundException` que el detalle: una serie sin episodios da un 404 idéntico a una inexistente; pide los ids y, si no hay ninguno, devuelve `[]` sin más consultas; carga las series con géneros (`findAllWithGenresByIdIn`), reconstruye el orden y añade los recuentos con `SeriesEpisodeCounts.toVisibleResponses`, que **descarta las series que ya no tienen recuento**: si el panel borra el último episodio de una candidata entre la consulta de ids y la de recuentos (READ COMMITTED), no se cuela una serie oculta con 0 episodios (incidencia QA-SS-1). Por eso la lista puede salir más corta que `limit`. Coste: 4 sentencias con resultados, 2 sin ninguno. El listado paginado tiene la misma carrera, pero ahí filtrar rompería `size`/`totalElements` (pendiente en el plan, 2.7).
- **Contrato:** como la tabla de §14.7, con `SeriesResponse` en lugar de `MovieResponse` y el 404 «Serie no encontrada».
- **Seguridad:** ninguna regla nueva; la ruta cae en la lectura de `/api/series/**` (autenticados) y cualquier otro método, en la de escritura (solo ADMIN).
- **Tests:** `SimilarSeriesQueryContract` (H2 y PostgreSQL: orden, ocultas, origen sin episodios, límite, número de sentencias), `controller/SimilarSeriesIntegrationTest` (orden de punta a punta, la serie oculta nunca aparece, 404 idéntico, límites, 401/403/`HEAD`, coste), `controller/SimilarSeriesQaIntegrationTest` (de `qa`: 404 indistinguible por `GET` y `HEAD` con las mismas cabeceras, límites repetidos, subrutas, cambios del panel, último episodio), `service/SeriesServiceSimilarTest` y `service/SeriesEpisodeCountsTest` (Mockito).

### 14.8 «Me gusta», géneros favoritos y recomendaciones (las consultas)

Tablas en §5.1 (`V8` y `V11`). Todas las consultas son SQL nativo en los repositorios, sin entidad propia (por qué, en §5.4, «V8»):

| Método | Qué hace |
| :--- | :--- |
| `MovieRepository.findLikedByUserId(userId)` → `List<Movie>` | Películas que le gustan, por `user_liked_movies.created_at` desc y `id` desc (índice `idx_liked_movies_user_created_at`); géneros por lotes |
| `SeriesRepository.findVisibleLikedByUserId(userId)` → `List<Series>` | Igual, pero **solo series con episodios** (`EXISTS` sobre `episodes`): una serie oculta no sale, aunque su «me gusta» se conserva |
| `addLike(userId, id, Instant likedAt)` → `int` (en los dos repositorios) | `INSERT ... ON CONFLICT DO NOTHING`: 1 si es nuevo, 0 si ya le gustaba |
| `removeLike(userId, id)` → `int` | `DELETE`: 1 si le gustaba, 0 si no (nunca falla) |
| `UserRepository.hasVisibleLikes(userId)` → `boolean` | ¿Algún «me gusta» de una película o de una serie con episodios? (la parte `LIKES` de `basis`, §14.9) |
| `MovieRepository.findRecommendedMovieIds(userId, limit)` / `SeriesRepository.findRecommendedSeriesIds(userId, limit)` → `List<Long>` | Ids recomendados, ya ordenados; se cargan con `findAllWithGenresByIdIn` (el de series es nuevo) |
| `GenreRepository.findFavoritesByUserId(userId)` → `List<Genre>` | Géneros favoritos del usuario (`V11`), por nombre e `id`; incluye los que se quedaron sin títulos |
| `GenreRepository.clearFavorites(userId)` → `int` y `addFavorites(userId, Collection<Long> genreIds, Instant chosenAt)` → `int` | Sustituir la lista entera, **en la misma transacción**: `DELETE` de todos y un único `INSERT ... SELECT ... FROM genres WHERE id IN (:genreIds)` (ids repetidos entran una vez, inexistentes no entran; devuelve las filas insertadas). `addFavorites` nunca con una lista vacía |
| `UserRepository.markGenresOnboarded(userId, Instant now)` → `int` | Cierra la pregunta de bienvenida sin pisar la primera fecha (`COALESCE`). Desde el 2026-11-08 solo se llama si la fecha es nula; el cerrojo del `PUT` es `findForUpdateById` (§5.4, «V11») |
| `UserRepository.hasFavoriteGenres(userId)` → `boolean` | ¿Tiene algún género favorito? Primer filtro, barato, de la parte `GENRES` de `basis`: no mira si conservan títulos (eso lo comprueba después `GenreBasedRecommender`, §14.9) |
| `GenreRepository.findWithVisibleTitles()` → `List<Genre>` | Géneros que se pueden elegir: con alguna película o alguna serie con episodios (`HAS_VISIBLE_TITLES`), por nombre e `id` |
| `GenreRepository.findIdsWithVisibleTitles(Collection<Long> ids)` → `List<Long>` | De los ids pedidos, los que existen y tienen títulos visibles (cada uno una vez); para validar el `PUT` |

**Idempotencia con `ON CONFLICT DO NOTHING`.** Dar «me gusta» dos veces no es un error: la segunda vez no inserta nada y **conserva la fecha original** (repetirlo no sube el título al principio). Frente a «comprobar y luego insertar» (lo que hace «Mi lista»), no tiene carrera: con dos peticiones simultáneas, PostgreSQL hace esperar a la segunda y no inserta, sin violar la clave primaria (que abortaría la transacción). No es SQL estándar, pero H2 lo acepta en modo PostgreSQL **sin columnas de conflicto** (`ON CONFLICT (user_id, movie_id)` no lo entiende); por eso se prueba en los dos motores. Solo ignora el duplicado: si el título no existe, la clave foránea sigue fallando (`23503`; `23506` en H2) y el servicio lo traduce a 404 (§14.9).

**El criterio de recomendación** (primera versión, sin IA):

1. **Peso de cada género** = cuántos de tus «me gusta» lo tienen **+ 2 si es uno de tus géneros favoritos** (`V11`, constante `MovieRepository.FAVORITE_GENRE_WEIGHT`). Cuentan los «me gusta» de películas **y** los de series (el catálogo de géneros es común: si te gustan series de terror, querrás películas de terror), pero solo las series visibles, para que la recomendación se base exactamente en lo que ves en «Te gusta». **Por qué 2** (decisión del autor): un género elegido a propósito dice más que un solo «me gusta» (que suma 1 a cada género del título, aunque sea secundario), pero no tapa lo que demuestras con el uso: en cuanto tres títulos que te gustaron comparten un género que no elegiste, ese género ya pesa más que uno elegido. **Con solo favoritos y ningún «me gusta» también hay recomendaciones**: es el caso de una cuenta nueva que contestó la pregunta de bienvenida.
2. **Puntuación de una candidata** = suma de los pesos de sus géneros. Una película que comparte dos géneros con un título que te gusta suma por los dos (**cuenta 2**): más géneros en común = más parecida, el mismo criterio que «similares» (§14.6). Y un género presente en muchos de tus «me gusta» pesa más.
3. Se **excluyen** los títulos que ya te gustan (los de otros usuarios no cuentan para nada); las series candidatas deben tener episodios.
4. **Desempate:** `created_at` desc y `id` desc (lo más nuevo primero, como el catálogo con `createdAt desc`). Orden total: dos llamadas devuelven lo mismo.

```sql
SELECT mg.movie_id
FROM (SELECT gustos.genre_id, SUM(gustos.peso) AS peso FROM (
        SELECT g.genre_id, 1 AS peso FROM user_liked_movies l JOIN movie_genres g ON g.movie_id = l.movie_id
         WHERE l.user_id = :userId
        UNION ALL
        SELECT g.genre_id, 1 AS peso FROM user_liked_series l JOIN series_genres g ON g.series_id = l.series_id
         WHERE l.user_id = :userId AND EXISTS (SELECT 1 FROM episodes e WHERE e.series_id = l.series_id)
        UNION ALL
        SELECT f.genre_id, 2 AS peso FROM user_favorite_genres f
         WHERE f.user_id = :userId
      ) gustos GROUP BY gustos.genre_id) pesos
JOIN movie_genres mg ON mg.genre_id = pesos.genre_id
JOIN movies m        ON m.id = mg.movie_id
WHERE NOT EXISTS (SELECT 1 FROM user_liked_movies ya WHERE ya.user_id = :userId AND ya.movie_id = mg.movie_id)
GROUP BY mg.movie_id, m.created_at
ORDER BY SUM(pesos.peso) DESC, m.created_at DESC, mg.movie_id DESC
FETCH FIRST :limit ROWS ONLY
```

La subconsulta `pesos` es una constante compartida (`MovieRepository.GENRE_WEIGHTS`; antes de la `V11`, `LIKED_GENRE_WEIGHTS`, que contaba filas con `COUNT(*)`), para que películas y series no puedan pesar los géneros de forma distinta; la de series cambia `movie_genres`/`movies` por `series_genres`/`series` y añade el `EXISTS` de episodios. Cada rama del `UNION ALL` aporta una fila por (título que te gusta, género) con valor 1, o por género favorito con valor 2, y `SUM` las junta por género (tiene que ser `UNION ALL`: un `UNION` a secas quitaría las filas repetidas y un género gustado en dos títulos pesaría como uno). Cada fila del join es un género compartido, así que `SUM(peso)` por título es la puntuación. Sin «me gusta» ni favoritos, `pesos` está vacía y el resultado también. Un género borrado deja de contar solo (la cascada de la `V11` borra sus filas de favoritos). Sigue siendo SQL estándar, igual en H2. Como en §14.6, solo ids (el `LIMIT` se aplica a títulos, no a filas título×género) y después `findAllWithGenresByIdIn`, que no conserva el orden: **dos sentencias por tipo** de título.

**`EXPLAIN ANALYZE` (PostgreSQL 16 temporal, datos sintéticos: 20 géneros, 20 000 películas, 2 000 series, 5 000 usuarios, 125 000 «me gusta»).** Todo lo que depende del usuario usa índices: sus «me gusta» con `idx_liked_*_user_created_at` (o la PK), sus géneros con la PK de `movie_genres`/`series_genres`, el `EXISTS` de episodios con `uk_episodes_series_season_episode` (*index only scan*). La sección «Te gusta» tarda 0,2 ms; `hasVisibleLikes`, 0,02 ms (para en la primera fila); borrar una película resuelve la cascada de sus «me gusta» en 0,1 ms con `idx_liked_movies_movie_id`. La recomendación de películas tarda 15 ms con un solo «me gusta» (2 géneros, 3 000 candidatas) y 35 ms con 20 (sus géneros cubren todo el catálogo: las 20 000 son candidatas); la de series, 7 ms. Con tantas candidatas el plan es `Seq Scan` + `Hash Join` + *top-N heapsort*, que es lo barato: hay que puntuarlas todas para saber cuáles son las mejores. **El coste crece con el catálogo de tus géneros, no con el número de usuarios.** Para un catálogo mucho mayor la solución no sería otro índice sino precalcular las recomendaciones (o el recomendador futuro con IA).

**Con los géneros favoritos (`V11`), medido otra vez** (mismos datos y además 18 600 gustos, de 3 a 5 por usuario): la rama nueva del `UNION ALL` lee los favoritos del usuario por la PK (`pk_user_favorite_genres`, empieza por `user_id`) y no cambia el resto del plan. Una cuenta nueva con 3 favoritos y ningún «me gusta»: 18 ms en películas (5 600 candidatas) y 4 ms en series. Un usuario con 23 «me gusta» y 3 favoritos: 37 ms en películas (casi todo el catálogo es candidato) y 5 ms en series. Los géneros que se pueden elegir (`findWithVisibleTitles`), 0,15 ms; los favoritos de un usuario, 0,05 ms; borrar un género que está en los gustos de 5 000 usuarios, 2,5 ms (la cascada usa `idx_favorite_genres_genre_id`).

**Tests:** los casos están una vez en `repository/LikesQueryContract` (patrón de §14.6) y se ejecutan en H2 (`LikesRepositoryIntegrationTest`) y en PostgreSQL real (`postgres/PostgresLikesIntegrationTest`): dar dos veces = un registro con la fecha original, quitar lo que no existe, clave foránea con un título inexistente, orden por fecha del «me gusta», series ocultas, cascada al borrar película/serie/usuario, puntuación, «cuenta 2», mezcla de películas y series, exclusión, desempate, límite, un oráculo pseudoaleatorio calculado en Java y el número de sentencias. Los de los géneros favoritos, igual, en `repository/FavoriteGenresQueryContract` (H2: `FavoriteGenresRepositoryIntegrationTest`; PostgreSQL: `postgres/PostgresFavoriteGenresIntegrationTest`): sustituir la lista (y que un fallo deje la anterior), ids repetidos o inexistentes, géneros que se pueden elegir y validación de ids, cerrar la pregunta sin pisar la primera fecha, cascadas, **solo favoritos dan recomendaciones**, **un favorito vale exactamente 2 «me gusta»** (con las fechas dispuestas para que 1 o 3 dieran otro orden), favorito y «me gusta» del mismo género se suman, quitar un favorito lo saca de los pesos y un oráculo pseudoaleatorio con favoritos. En PostgreSQL, además, la concurrencia real: una segunda sustitución espera a la primera y gana entera, y varias simultáneas dejan exactamente una de las listas, nunca una mezcla.

### 14.9 «Me gusta», géneros favoritos y recomendaciones (servicios y endpoints)

Las consultas están en §14.8; aquí, cómo se exponen. Todo cuelga de `/api/users/me/...`, usa el id **del token** y cae en `anyRequest().authenticated()` de `SecurityConfig` (no hizo falta ninguna regla nueva); las escrituras, con la cookie de sesión, exigen `X-Requested-With` (403 `CSRF_REJECTED`, documentado por `CookieAuthOperationCustomizer`).

**Contrato de los «me gusta»** (`LikeController` → `LikeService`, un solo servicio para películas y series: las seis operaciones son simétricas y comparten la traducción de errores):

| Petición | Respuesta |
| :--- | :--- |
| `GET /likes/movies` | 200 `MovieResponse[]`, por fecha del «me gusta» desc e `id` desc (2 sentencias: lista + géneros por lotes) |
| `GET /likes/series` | 200 `SeriesResponse[]` (el resumen de los listados, con recuentos), mismo orden, **solo series con episodios** (3 sentencias: lista + recuentos + géneros) |
| `PUT /likes/movies/{id}` | 204 (nuevo o ya le gustaba: conserva la fecha original); 404 «Película no encontrada» si no existe (el mismo cuerpo que el detalle) |
| `PUT /likes/series/{id}` | 204; 404 «Serie no encontrada» si no existe **o no tiene episodios**, indistinguibles |
| `DELETE /likes/{movies,series}/{id}` | 204 **siempre**: le gustara o no, exista o no, esté oculta o no |

- **¿Por qué `PUT`/`DELETE` y no `POST` como «Mi lista»?** El «me gusta» es un estado: repetir cualquiera de las dos deja lo mismo, que es la semántica de `PUT` y `DELETE`. Así un doble clic o dos pestañas nunca dan error (con `POST`, repetir sería un 409). El `DELETE` sin 404 tampoco revela nada: la respuesta es la misma en todos los casos, también para una serie oculta.
- **La fecha** sale del `Clock` de la aplicación (el bean de `SecurityConfig`), no de la base de datos: los tests pueden fijarla y un recomendador futuro tendrá una hora coherente con el resto.
- **Carrera con un borrado.** El `PUT` comprueba antes que el título existe (`existsById`; en series, `episodeRepository.existsBySeriesId`, que responde a la vez «existe» y «tiene episodios»). Si se borra entre esa comprobación y el `INSERT`, la clave foránea lo rechaza (`ON CONFLICT DO NOTHING` solo ignora el duplicado) y `LikeService.translateInsertViolation` lo traduce **solo con el `SQLSTATE` y el nombre de la restricción**: en PostgreSQL esa excepción deja la transacción abortada y no admite más consultas. Si la restricción es `fk_liked_*_user` (la cuenta se borró durante la petición), 404 «Usuario no encontrado»; cualquier otra clave foránea, el 404 del título; lo demás se relanza (500 genérico). No hace falta comprobar antes si ya le gustaba: el `ON CONFLICT` lo resuelve sin carrera.

**Contrato de los géneros favoritos** («Tus gustos»; `FavoriteGenreController` → `FavoriteGenreService`). Resuelven el «arranque en frío»: una cuenta nueva no tiene «me gusta» y, sin ellos, no había recomendaciones. Mismo patrón que los «me gusta»: SQL directo sobre `user_favorite_genres`, sin colección en `User` y sin cargar la cuenta.

| Petición | Respuesta |
| :--- | :--- |
| `GET /api/users/me/genres` | 200 `GenreResponse[]` (`{ id, name }`), por nombre. **Solo los que siguen teniendo algún título visible** (decisión del orquestador): un favorito que se quedó sin títulos sigue en la base de datos, pero no se muestra, para que lo que el usuario ve sea exactamente lo que puede volver a guardar y lo que nombra el inicio («Porque te gustan…»). Vuelve a salir si el género recupera títulos y desaparece del todo al guardar otra lista. Dos consultas (favoritos + `findIdsWithVisibleTitles`); una si no tiene ninguno |
| `GET /api/users/me/genres/options` | 200 `GenreResponse[]`: los géneros con alguna película o serie con episodios (`findWithVisibleTitles`), por nombre. Un género vacío no se ofrece: no daría ninguna recomendación |
| `PUT /api/users/me/genres` con `{ "genreIds": [..] }` | 200 con la lista guardada (la misma forma que el `GET`). Sustituye la lista entera y es idempotente. Válido: **lista vacía** («Ahora no» en la bienvenida o quitar los gustos) **o de 3 a 5 ids distintos** de géneros con títulos visibles. Si no, 400 `VALIDATION_ERROR`, siempre en `validationErrors.genreIds`: sin `genreIds` o `null` («Indica los géneros: entre 3 y 5, o una lista vacía si no quieres elegir ninguno.»), otro número («Elige entre 3 y 5 géneros, o ninguno.»), repetidos («Hay géneros repetidos.»), o un `null`, inexistente o sin títulos («Alguno de los géneros no existe o no tiene títulos.»); un id que no es entero, 400 `MALFORMED_REQUEST`. Una petición rechazada no cambia la lista ni cierra la pregunta. 404 si la cuenta se borró durante la petición |

- **Por qué un `PUT` de la lista entera** y no altas y bajas de uno en uno: la regla de 3 a 5 es sobre el conjunto (de uno en uno habría estados intermedios inválidos) y la interfaz edita un conjunto y pulsa «Guardar». Responde la lista (no 204) para que el cliente pinte lo que quedó, en el orden del servidor.
- **Por qué la validación está en el servicio** y no en el DTO (`FavoriteGenresRequest` solo lleva `@NotNull`): «vacía o de 3 a 5» no cabe en `@Size`, la existencia depende de la base de datos, y un `@NotNull` en los elementos pondría el error en `genreIds[1]` en vez de en `genreIds`. **Orden:** primero el número (acota todo lo demás: una lista de 10 000 ids no llega a la base de datos), después `null` y repetidos (sin consultar; `[1, 1, 2]` no se «arregla»: parece de 3 y son 2, y el cliente tiene un fallo que debe ver) y por último una sola consulta, `findIdsWithVisibleTitles`, con la misma condición que las opciones.
- **Orden obligatorio de la escritura**, en una transacción (`@Transactional`): `findForUpdateById(userId)` **primero**, que bloquea la fila del usuario para que dos `PUT` simultáneos vayan en fila y gane entero el último (sin el cerrojo, la lista podía acabar mezclada y con más de cinco géneros; §5.4, «V11»); si no existe, 404. Después `markGenresOnboarded` **solo si la fecha es nula**. Después se leen **todas** las filas guardadas (`findFavoritesByUserId`, también las de géneros sin títulos) y, **si el conjunto pedido es el mismo, no se escribe nada** y se devuelve la lista (BAJA-1, 2026-11-08: antes cada `PUT` idéntico hacía `UPDATE` + `DELETE` + `INSERT`, y un bucle generaba filas muertas). Si cambia, `clearFavorites` (si había alguno) y, si la lista no está vacía, `addFavorites`: si inserta menos filas que ids validados (un género se borró entre medias), se lanza la misma excepción de validación para que la transacción deshaga también el borrado. La validación va antes del cerrojo para no tener la fila bloqueada mientras tanto: el único hueco (un género que pierda sus títulos justo entonces) es inofensivo.

**La pregunta de bienvenida en `/api/users/me`.** `GET` y `PATCH /api/users/me` devuelven `CurrentUserResponse`, que es `UserResponse` más `genresOnboardingPending: boolean` = rol `USER` **y** `users.genres_onboarded_at` nula (`UserMapper.toCurrentUserResponse`). Un ADMIN nunca la tiene pendiente (lo decide el rol, no una fecha rellenada al crearlo: así ninguna cuenta ADMIN la ve, la cree quien la cree) y las cuentas que existían antes de la `V11` tampoco (la migración les rellenó la fecha; decisión del autor: solo ven la tarjeta del inicio). Cualquier `PUT` válido la cierra, también con la lista vacía. **Por qué un DTO propio:** `UserResponse` es también el del listado del panel (`GET /api/users`), y ese dato es un detalle de la interfaz de cada usuario, no información de gestión; el `PATCH` devuelve el mismo tipo que el `GET` porque el frontend sustituye con él su copia del usuario y, con `UserResponse`, perdería el campo.

**Recomendaciones** (`GET /api/users/me/recommendations?limit=12`, `limit` de 1 a 24; fuera, 400 `VALIDATION_ERROR` con `validationErrors.limit`). Responde `{ "basis": "NONE" | "GENRES" | "LIKES" | "GENRES_AND_LIKES", "movies": MovieResponse[], "series": SeriesResponse[] }`, cada lista con `limit` títulos como mucho y ya ordenada (criterio en §14.8). **`basis` sustituye a `basedOnLikes`** (cambio de contrato de los géneros favoritos; `basedOnLikes: true` equivale hoy a `LIKES` o `GENRES_AND_LIKES`): con dos señales, el inicio necesita saber cuáles hay para decir la verdad («Porque te gustan Acción y Drama» solo es cierto con géneros elegidos). Es el enum `dto/RecommendationBasis` (`RecommendationBasis.of(tieneGéneros, tieneMeGusta)`). Solo cuentan las señales que **pueden** dar recomendaciones, las que ve el usuario: «me gusta» visibles y géneros favoritos que conservan algún título visible. `NONE` (ni lo uno ni lo otro) → listas vacías; con base pero sin nada nuevo que proponer (ya le gusta todo lo de sus géneros), la base que corresponda y listas vacías.

Está repartido en tres piezas para que el criterio se pueda cambiar (p. ej. por una IA) **sin tocar el controlador, el contrato ni el frontend**:

1. **`service/recommendation/Recommender`**, una interfaz (`Recommendations recommend(Long userId, int limit)`). Es la excepción a «servicios sin interfaz»: aquí sí se sabe que habrá una segunda implementación. Devuelve `Recommendations` (`basis` + **ids**, no DTOs): decidir qué recomendar y cargar los títulos son trabajos distintos, y así una implementación nueva no tiene que saber nada de JPA, de la carga diferida ni de qué series son visibles. Las listas se copian (`List.copyOf`: inmutables y sin `null`), y `NONE` con títulos se rechaza al construirlo (el inicio diría «elige tus gustos» mientras muestra recomendaciones: una estrategia que recomiende sin señales del usuario necesitaría un valor nuevo del enum).
2. **`GenreBasedRecommender`** (`@Component`), la implementación de hoy (fórmula y el porqué del 2 en su Javadoc y en §14.8): `hasVisibleLikes` y `hasFavoriteGenres` (dos `EXISTS`); si hay favoritos, comprueba que **alguno conserva títulos visibles** (`findFavoritesByUserId` + `findIdsWithVisibleTitles`, como mucho cinco géneros). Así un usuario cuyos favoritos se quedaron todos vacíos recibe `NONE` (y el inicio le invita a elegir otros) y no `GENRES` sin ninguna recomendación posible ni ningún género que nombrar. Sin ninguna señal, `Recommendations.none()` **sin más consultas** (el caso de todo usuario nuevo que aún no ha elegido nada); si no, `findRecommendedMovieIds` y `findRecommendedSeriesIds` con el mismo límite. Antes de los géneros favoritos cortaba con `!hasVisibleLikes`, así que con solo favoritos no habría devuelto nada. Para sustituirla basta otra clase que implemente la interfaz con `@Primary`.
3. **`RecommendationService`**, lo que no debe depender de la implementación, dentro de un `@Transactional(readOnly = true)`: valida el límite (defensa en profundidad: acaba en un `FETCH FIRST`), quita ids repetidos y recorta al límite por si una implementación no cumple su contrato, carga los títulos con `findAllWithGenresByIdIn` (películas; series + recuentos con `SeriesEpisodeCounts`), **reconstruye el orden** de los ids (el `IN` no lo conserva) y descarta lo que ya no se puede mostrar: un título borrado entretanto o una serie sin episodios (no está en los recuentos, así que filtrarla no cuesta ninguna consulta). Una lista de ids vacía no lanza su carga.

**Coste medido** (estadísticas de Hibernate): **2 sentencias** sin «me gusta» ni favoritos (los dos `EXISTS`); con «me gusta» y sin favoritos, **4** sin candidatas y **7** con resultados (2 comprobaciones + 2 de ids + películas + series + recuentos); con favoritos, 2 más (favoritos + cuáles son visibles): **6** y **9**. Sea cual sea el límite o el número de títulos.

**Tests.** `controller/LikesIntegrationTest` (MockMvc, datos confirmados de verdad): idempotencia y fecha conservada, fecha del reloj, 404 de película inexistente y de serie oculta con el mismo cuerpo que una inexistente y que el detalle, `DELETE` siempre 204, orden por fecha con desempate, una serie que se queda sin episodios y vuelve, aislamiento entre usuarios, cascada al borrar el título, la clave foránea del usuario → «Usuario no encontrado», 401 en las seis rutas, 403 `CSRF_REJECTED` con cookie sin cabecera, 400 con un id no numérico y el coste de los listados. `controller/RecommendationsIntegrationTest`: `basis` en los cuatro casos (solo favoritos da `GENRES`, solo «me gusta» `LIKES`, los dos `GENRES_AND_LIKES`, ninguno `NONE`; un favorito sin títulos visibles no cuenta; los favoritos y «me gusta» de otro usuario no influyen), **un favorito pesa exactamente como 2 «me gusta» de punta a punta** (fechas dispuestas para que 1 o 3 dieran otro orden), orden por pesos con desempates, exclusión de lo que ya gusta y de las series ocultas, un «me gusta» de una serie oculta que no cuenta, límite por defecto y explícito, 400, 401 y el número de sentencias. `controller/FavoriteGenresIntegrationTest` (MockMvc, sin `@Transactional`: el `UPDATE` masivo de `markGenresOnboarded` no refrescaría la cuenta cargada en una sesión compartida entre peticiones): `genresOnboardingPending` (USER nuevo, también registrado por la API, `true`; tras un `PUT`, también vacío, `false`; un `PUT` rechazado no la cierra; ADMIN y cuenta anterior a la `V11`, `false`; sale en el `PATCH` y no en el listado del panel), opciones, `PUT` de 3 y de 5, sustitución, lista vacía, idempotencia que conserva la primera fecha, un `PUT` idéntico (en otro orden) que no escribe nada (fechas intactas y 3 sentencias en vez de 5), una lista distinta que comparte géneros y sí sustituye, cada 400 con su mensaje (1, 2, 6 y 10 000 ids, repetidos, inexistente, sin títulos, `null`, sin lista, id no numérico), un rechazo no toca la lista anterior, un favorito que se queda sin títulos no sale en el `GET` y vuelve, aislamiento entre usuarios, un ADMIN también guarda gustos, 404 de una cuenta borrada, 401 y las recomendaciones tras guardar. Unitarios (Mockito): `service/LikeServiceTest` (traducción de cada violación, hora del `Clock`, sin `INSERT` si el título no es visible), `service/FavoriteGenreServiceTest` (orden obligatorio de la escritura, validación sin consultas cuando no hace falta, 404 sin borrar, menos filas insertadas → excepción para deshacer, filtro del `GET`), `service/RecommendationServiceTest` (orden, descartes, duplicados, límite, sin cargas vacías, `basis` intacta) y `service/recommendation/GenreBasedRecommenderTest` (cada combinación de señales, favorito sin títulos, sin consultas de más, invariantes de `Recommendations`). La carrera real con PostgreSQL (borrado entre la comprobación y el `INSERT` → 404, sin fila huérfana) está en `postgres/PostgresIntegrityRaceTranslationQaIntegrationTest`.

### 14.10 Valoraciones de 1 a 5 estrellas

Cada usuario puede poner de 1 a 5 estrellas a una película o a una serie, y todos ven la nota media. **Conviven con el «me gusta»** (decisión de diciembre de 2026): el corazón sigue siendo la señal de las recomendaciones (§14.8, sin cambios) y las estrellas son una opinión que se suma a una media pública. Sustituir el corazón habría obligado a migrar los «me gusta» y a reescribir `GenreBasedRecommender`; añadir las estrellas no rompe nada de lo que ya funciona. Esquema en §5.4, «V17».

**Contrato** (`TitleRatingResponse` = `{ "average": 4.2 | null, "count": 12, "userRating": 3 | null }`):

| Petición | Respuesta |
| :--- | :--- |
| `GET /api/movies/{id}/rating` | 200; 404 «Película no encontrada» si no existe (el mismo cuerpo que el detalle) |
| `GET /api/series/{id}/rating` | 200; 404 «Serie no encontrada» si no existe **o no tiene episodios**, indistinguibles |
| `PUT /api/users/me/ratings/{movies,series}/{id}` con `{ "rating": 1..5 }` | 200 con el resumen ya actualizado; 400; 404 como arriba |
| `DELETE /api/users/me/ratings/{movies,series}/{id}` | 200 con el resumen (`userRating: null`), **idempotente** (200 aunque no hubiera nota); 404 como arriba |

- **`average`** = `SUM / COUNT` con `BigDecimal` y **un decimal `HALF_UP`** (`mapper/RatingMapper`): 4, 4 y 5 dan `4.3`; 4 y 5, `4.5`; un único 5, `5.0`. Es `null` con `count == 0` (no hay media que mostrar, y 0 sería una nota falsa). Sin `double`, para que el redondeo sea exacto.
- **`userRating`** es siempre la nota del usuario **del token** (`@AuthenticationPrincipal`): las lecturas van por la ruta del catálogo, pero el dato personal nunca sale de la URL, así que no hay IDOR. Nunca se ve la nota de otro.
- **Validación:** `RatingRequest` (`@NotNull @Min(MIN_RATING) @Max(MAX_RATING) Integer`, con las mismas constantes que el `CHECK` de la V17): `0`, `6` o `null` → 400 `VALIDATION_ERROR` en `validationErrors.rating`; `4.5`, `"5"`, `true` o `[4]` → 400 `MALFORMED_REQUEST` (lo hace `StrictJsonScalarsConfig`, sin código nuevo).
- **Por qué `PUT`/`DELETE` y no `POST`:** la nota es un estado, como el «me gusta». **Por qué devuelven el resumen y no 204** (al contrario que los «me gusta»): la media cambia con cada voto y así el cliente la pinta sin otra petición.
- **Seguridad:** no hizo falta ninguna regla nueva. Los `GET` caen en la lectura autenticada del catálogo; cualquier otro método sobre `/api/{movies,series}/{id}/rating` es solo ADMIN por la regla de cierre (y da 405: no existe); las escrituras personales caen en `anyRequest().authenticated()` y, con cookie, exigen `X-Requested-With`. Una cuenta sin verificar no llega (el filtro JWT la rechaza).
- **`service/RatingService`** comprueba antes que el título existe (`existsById`; en series, `episodeRepository.existsBySeriesId`, como `LikeService`): una serie oculta da la misma `SeriesNotFoundException` en las seis operaciones, **también el `DELETE`** de una que el usuario sí había valorado (su nota se conserva y vuelve a contar si la serie recupera un episodio). La carrera «se borró entre medias» la rechaza la clave foránea y se traduce con `SqlStates.isForeignKeyViolation`: `fk_*_ratings_user` → 404 «Usuario no encontrado»; cualquier otra clave foránea → el 404 del título; y no se hace ninguna consulta más (en PostgreSQL la transacción queda abortada). El `PUT` no vuelve a leer la nota propia: devuelve la que acaba de escribir (la fila queda bloqueada hasta el *commit*); el resumen sí se lee en la misma transacción.
- **Riesgos aceptados** (revisión de `security`, diciembre de 2026): (1) con pocos votos, la media permite deducir la nota de quien votó (con uno solo, se ve tal cual). Es inherente a toda media pública (IMDb o Filmaffinity la muestran desde el primer voto), la API no expone identidades ni fechas por voto, y **un mínimo de votos no protegería**: el atacante votaría para alcanzar el umbral y restaría su nota. Si algún día se quiere un umbral, sería por calidad estadística («aún pocas valoraciones»), no por seguridad. (2) Las escrituras no tienen límite de frecuencia propio, como los «me gusta» y el progreso (punto 11 de la lista de seguridad del plan). Inflar la media exige muchas cuentas verificadas con CAPTCHA; lo que sí puede hacer una cuenta es alternar 1 y 5 sin parar, y como `rating` está en el índice cada cambio deja una tupla muerta (sin actualización HOT). Se resolverá con el límite común de las rutas `/me`.

**Frontend.** `components/TitleRatingSection.tsx`, en la página de película (una banda bajo «Ficha») y en la de serie (columna lateral bajo la ficha; en móvil y tableta, debajo). Se adapta a su contenedor (`@container`): en la película, desde 36 rem, la media y «Tu valoración» van en dos columnas. Muestra la **nota media** («4,2 de 5 · 12 valoraciones», con `Intl.NumberFormat('es-ES')`; «1 valoración (la tuya)» si la única es la del usuario) o «Aún no tiene valoraciones.», y **«Tu valoración»**: un `<fieldset>` con cinco radios nativos ocultos con `sr-only` (no `display: none`, que los quitaría del árbol de accesibilidad), cada estrella una zona de 44 × 44 px con el anillo de foco en la etiqueta (`has-focus-visible:`), y una descripción por `aria-describedby` que explica la diferencia con «Me gusta». Textos y rutas en `lib/ratings.ts`; datos en `hooks/useTitleRating.ts` (TanStack Query, clave `queryKeys.ratings.title(kind, id)`, que ningún cambio del catálogo invalida).

- **Se guarda con el botón «Guardar valoración», no al pulsar una estrella.** En un grupo de radios, cada flecha del teclado cambia la opción marcada: guardar en cada cambio mandaría varios `PUT` y varios avisos al recorrer el grupo (la guía de formularios lo desaconseja). La línea de estado dice siempre qué falta («Has elegido 3 de 5. Pulsa «Guardar valoración» para que cuente en la media.»).
- **Sin cambio optimista:** la media depende de los votos de los demás y del redondeo del servidor; calcularla en el cliente enseñaría una cifra que nunca ha existido. La estrella elegida cambia al instante en local; si guardar falla, sigue marcada para reintentar. Tras la respuesta, `cancelQueries` y `setQueryData` con lo que devuelve el servidor (§19.3); una respuesta que llega con otra sesión se descarta (`currentSessionKey`), y no puede haber dos cambios a la vez del mismo título.
- **El foco al quitar la nota** (bug QA-R1, diciembre de 2026). «Quitar mi valoración» desaparece al quitarla; si tenía el foco, este pasa a la línea de estado (`tabIndex=-1`) y no se pierde en `<body>` (WCAG 2.4.3). La marca `removeRequested` que lo decide la apaga **el efecto que pinta la nota quitada**, no el código que espera a la petición: TanStack avisa a los componentes con un `setTimeout(0)`, así que la promesa se resolvía antes de ese render y la marca llegaba apagada. Los tests no lo veían porque `src/test/setup.ts` cambia ese planificador por `queueMicrotask`; `TitleRatingSection.focusTiming.test.tsx` restaura el de la aplicación solo en ese archivo. Lección: **si un comportamiento depende del orden de los avisos de TanStack, pruébalo con el planificador real.**

**Tests.** Backend: `controller/RatingsIntegrationTest` y `RatingsQaIntegrationTest` (contrato completo, redondeo, series ocultas con el mismo cuerpo en las seis operaciones, idempotencia, 400 por cada forma de nota inválida, 401, 403 `CSRF_REJECTED`, `HEAD`/`OPTIONS`/otros métodos, un ADMIN también valora, cascada, aislamiento entre usuarios, OpenAPI), `service/RatingServiceTest`, `mapper/RatingMapperTest` y `postgres/PostgresRatingApiIntegrationTest` (traducción de la clave foránea real y 8 `PUT` simultáneos). Frontend: `lib/ratings.test.ts`, `hooks/useTitleRating.test.tsx`, `components/TitleRatingSection.test.tsx` y `.focusTiming.test.tsx`, y el E2E `e2e/ratings.spec.ts` (poner, cambiar y quitar en película y serie con dos usuarios, el teclado, el foco, el cambio de sesión y 375 px).

---

## 15. Favoritos («Mi lista»)

Código: `FavoriteController` → `FavoriteService` → consultas de `UserRepository`.

### 15.1 Por qué SQL nativo y no la colección `favoriteMovies`

La forma «JPA de libro» de añadir un favorito sería:

```java
User user = userRepository.findById(userId).get();   // carga el usuario
user.getFavoriteMovies().add(movie);                  // carga TODA su lista (y sus géneros)
```

Para añadir **una** película, cargaría la lista entera. El proyecto lo hace con una sola sentencia sobre la tabla de unión:

```sql
INSERT INTO user_favorite_movies (user_id, movie_id) VALUES (?, ?);
DELETE FROM user_favorite_movies WHERE user_id = ? AND movie_id = ?;
```

### 15.2 Añadir: el flujo y la condición de carrera

`FavoriteService.addFavorite(userId, movieId)`:

1. ¿Existe la película? Si no → **404**.
2. ¿Existe el usuario? Si no → **404**.
3. ¿Ya está en la lista? (`isFavorite`) Si sí → **409** `MOVIE_ALREADY_IN_FAVORITES`.
4. `INSERT`.

**El problema:** si el usuario hace doble clic, llegan dos peticiones a la vez. Ambas pasan la comprobación 3 («todavía no está») y ambas intentan el `INSERT`. Una comprobación en Java no puede evitarlo.

**La solución:** la **clave primaria** `(user_id, movie_id)` de la base de datos. El segundo `INSERT` falla con una violación de unicidad, y el servicio la captura y la traduce a 409. Los tests contra PostgreSQL lo comprueban con 8 hilos a la vez: siempre 1 éxito y 7 respuestas 409, nunca un 500.

**Traducir bien el error.** `translateInsertViolation` mira el **código SQLSTATE** del error (un código estándar de 5 caracteres), no el texto del mensaje, que cambia según el motor y el idioma:

| SQLSTATE | Significa | Respuesta |
| :--- | :--- | :--- |
| `23505` | Clave duplicada | 409 «ya está en tu lista» |
| `23503` (PostgreSQL), `23506` (H2) | Clave foránea: la película se borró justo entre la comprobación y el `INSERT` | 404 «película no encontrada» |
| Cualquier otro | Un fallo de programación | Se relanza y acaba en 500 (queda registrado en el log) |

`findSqlState` recorre la cadena de causas porque el error del driver JDBC viene envuelto dos veces (Hibernate lo envuelve y Spring lo vuelve a envolver).

### 15.3 Quitar, vaciar y listar

- **Quitar**: primero se comprueba que la película existe (si no, 404 `RESOURCE_NOT_FOUND`); después el `DELETE` devuelve cuántas filas borró. Si es 0, la película no estaba en la lista → **404** `MOVIE_NOT_IN_FAVORITES`.
- **Vaciar**: un solo `DELETE ... WHERE user_id = ?`. Si ya estaba vacía, no es error (204).
- **Listar**: una consulta JPQL ordenada por título; los géneros se cargan por lotes.

### 15.4 Por título

`/by-title?title=...` busca con `findAllByTitleIgnoreCase`. Si no hay ninguna película, 404; si hay **más de una** con ese título, 409 `AMBIGUOUS_TITLE` («usa el id»). El título va como parámetro de consulta (`?title=`) y no en la ruta para que los espacios y caracteres especiales no den problemas. Un título con caracteres de control responde 400 `VALIDATION_ERROR` en `validationErrors.title` (la clase lleva `@Validated`; capítulo 13.3): antes un `%00` llegaba a PostgreSQL y daba un 409 falso.

---

## 15 bis. Series: temporadas y episodios

Las series se añadieron en octubre de 2026. Este capítulo reúne cómo funcionan de punta a punta; los capítulos generales (seguridad, errores, frontend) remiten aquí.

### 15 bis.1 Decisiones de diseño (y por qué)

| Decisión | Alternativa descartada | Por qué |
| :--- | :--- | :--- |
| **Tablas propias**, sin tocar `movies` | Un supertipo común «contenido» con herencia JPA | No arriesga nada de lo que ya funcionaba (películas, favoritos, los datos reales de Supabase). La migración solo crea tablas. A cambio se repiten algunas columnas |
| **La temporada es un número dentro del episodio** (`season_number`) | Una tabla `seasons` | Basta para el selector de temporadas y simplifica la API. Si algún día una temporada necesita título o año propio, se añade la tabla con una migración nueva |
| **Página propia** `/series/:id` | Modal, como las películas | Las temporadas y la lista de episodios no caben bien en un modal, y así la serie tiene una URL que se puede compartir |
| **Las series sin episodios no las ve el usuario** | Mostrarlas como «próximamente» | Evita páginas vacías; el administrador las prepara en el panel y aparecen solas con el primer episodio |
| **Episodios sin imagen propia** (usan la de la serie) | Columna `image_url` en `episodes` | No hacía falta en la primera versión; está anotado en el plan |

### 15 bis.2 Modelo de datos (`V3__create_series.sql`)

- `series`: título, sinopsis, `release_year`, `end_year` (**nulo = en emisión**; `CHECK` de años entre 1888 y 2100 y fin ≥ estreno), `image_url`, `created_at` y, desde la `V6`, `trailer_url` (opcional, solo YouTube normalizado; sección 5.4). Desde la `V6`, el `video_url` de los episodios es opcional.
- `series_genres`: el mismo catálogo de géneros que las películas. Borrar una serie limpia sus filas (cascada); borrar un género usado por una serie falla por clave foránea, y el servicio lo traduce a 409.
- `episodes`: `season_number`, `episode_number`, título, sinopsis opcional, duración y `video_url`, con `CHECK` (temporada, número y duración positivos) y **`UNIQUE (series_id, season_number, episode_number)`**: no puede haber dos «T1:E3» en la misma serie. Ese índice único empieza por `series_id`, así que sirve también para listar los episodios de una serie ya ordenados y para el `EXISTS` de visibilidad.
- `user_favorite_series`: «Mi lista» de series.
- **Cascadas en la base de datos:** al borrar una serie se borran sus episodios, sus géneros y sus favoritos; al borrar un usuario, sus favoritos de series.
- V3 **solo crea** tablas e índices (es segura sobre una base con datos), todas las restricciones tienen nombre (`pk_`, `fk_`, `ck_`, `uk_`, `idx_`) y **no usa `IF NOT EXISTS`**: si existiera ya una tabla `series` distinta, es mejor que falle de forma visible a que la adopte en silencio.
- **Supabase:** las tablas de V3 nacen sin RLS, pero el callback de Flyway (sección 5.4) las cierra en el mismo arranque; ya no hay que repetir el script a mano (capítulo 4.5). *(El aviso que lleva `V3__create_series.sql` en su cabecera quedó obsoleto, pero no se puede editar sin cambiar su checksum.)*

En Java (`entity/Series`, `entity/Episode`): `Episode.series` es `LAZY` con `@OnDelete(CASCADE)`. No se usa `CascadeType.REMOVE`, que cargaría y borraría los episodios uno a uno cuando la base de datos ya lo hace. **No hay colección `Series.episodes`**, porque los episodios se piden siempre con una consulta ordenada y una colección invitaría al N+1. **Tampoco hay colección de series favoritas en `User`**, porque el filtro JWT carga `User` en cada petición. Los favoritos de series son `INSERT`/`DELETE` nativos en `SeriesRepository`, como los de películas.

### 15 bis.3 La regla de visibilidad

Una serie **sin episodios** existe para el administrador pero no para el usuario:

- El listado y la búsqueda públicos usan `SeriesSpecification.hasEpisodes()`, un `EXISTS` sobre `episodes`; tampoco cuentan en `totalElements`.
- El detalle público usa `SeriesRepository.findVisibleById`: una serie vacía da **404 idéntico** (mismo estado y mismo cuerpo) al de una que no existe.
- Solo se puede añadir a favoritos una serie con episodios. Si una serie de la lista se queda sin episodios, **la fila se conserva pero no se muestra**, y reaparece sola cuando vuelve a tenerlos.
- El panel usa las **vistas de gestión** `GET /api/admin/series[/{id}]` (solo ADMIN), que sí incluyen las vacías.

**¿Por qué «idéntico»?** Los ids son secuenciales. Si una serie oculta respondiera distinto que una inexistente, un usuario podría recorrer los ids y descubrir qué está preparando el administrador. Por eso también quitar de favoritos una serie oculta que el usuario **no** tenía responde igual que una inexistente (`RESOURCE_NOT_FOUND`). La única excepción deliberada es quitar una que **sí** estaba en su lista: da 204, porque no le revela nada que no supiera. Lo comprueba `SeriesObjectLevelAuthorizationIntegrationTest` (fue un hallazgo de la revisión de `security`).

### 15 bis.4 API

Endpoints en el capítulo 13.1. Detalles:

- **DTOs:** `SeriesResponse` (listados, con `seasonCount` y `episodeCount`), `SeriesDetailResponse` (más `seasons`), `SeasonResponse { seasonNumber, episodes }` y `EpisodeResponse`. Las temporadas se construyen agrupando los episodios por `seasonNumber` (`TreeMap` en `SeriesMapper`). `endYear` y la sinopsis del episodio van como `null` explícito.
- **Validación:**
  - `SeriesRequest`: título ≤150, sinopsis ≤1000, `releaseYear` 1888–2100, `endYear` opcional en ese rango y no anterior al estreno (restricción de clase `@ValidSeriesYears`, que cuelga el error del campo `endYear`), portada con `@HttpsUrl(allowLocalCovers = true)` y entre 1 y 20 géneros.
  - `EpisodeRequest`: temporada 1–100, número 1–1000, título ≤150, sinopsis opcional ≤1000 (en blanco se guarda `null`), duración 1–600, `videoUrl` solo `https`.
- **Coste en consultas** (lo vigilan tests con Hibernate Statistics):
  - Una página cuesta ≤4 consultas, tenga 5 o 25 series: la página, el total, los géneros por lotes y **una** consulta agrupada con los recuentos de temporadas y episodios (`EpisodeRepository.countBySeriesIds`, a través de `SeriesEpisodeCounts`).
  - El detalle cuesta 2: la serie con sus géneros y sus episodios ordenados.
  - «Mi lista» cuesta ≤3.
- **Episodios:** el duplicado de temporada + número se comprueba **antes** de copiar los datos a la entidad. Si fuera después, Hibernate volcaría el cambio antes de la consulta. El `UNIQUE` queda como respaldo ante dos altas simultáneas: `saveAndFlush` y traducción por SQLSTATE (23505 → 409 `EPISODE_ALREADY_EXISTS`, clave foránea → 404). Las rutas de episodio buscan con `findByIdAndSeriesId`: cambiar el `seriesId` de la URL no permite tocar el episodio de otra serie (404).
- **Favoritos** (`/api/users/me/favorites/series`): mismo patrón que películas (capítulo 15). La ruta literal `/series` tiene prioridad sobre `/{movieId}`, y hay un test que lo comprueba con una película y una serie del mismo id.
- **Géneros:** borrar un género cuenta películas y series («lo usan 3 películas y 2 series», en singular o plural y omitiendo la parte que vale 0).
- **Código compartido con películas:** `controller/PageableFactory` (paginación y orden) y `specification/TitleSearch` (búsqueda por título sin mayúsculas ni acentos, con comodines escapados; antes `LikePatterns`). Se extrajeron de películas sin cambiar su comportamiento, para que las dos no puedan divergir.

### 15 bis.5 Frontend del usuario

- **Componentes genéricos.** Las piezas visuales de películas se generalizaron para servir a las dos: `PosterCard`, `PosterRow<T>`, `FeaturedBanner` y `MetaTags`, sobre un tipo común `CatalogItem` (`lib/types.ts`). `MovieCard`, `MovieRow`, `HeroBanner`… quedan como envoltorios finos con la misma API, y por eso sus tests no cambiaron. `useCatalog` se apoya en `usePagedCatalog`, que también usan las series, y `buildCatalogRows<T>` es genérica (`CatalogRow.items`).
- **`/series` (`SeriesPage`):** sin filtros, la misma estructura que la portada. Banner con la serie más reciente (marca «Novedad»; la acción principal «Más información» enlaza a su página, con sus temporadas y episodios; antes decía «Ver episodios», que se leía como «reproducir» aunque el banner no sabe si hay algo que ver (ver 20.9); si la serie tiene tráiler, «Ver tráiler» va detrás como secundaria, ver 21.4), «Novedades», filas por género (≥3 títulos **sin contar el del banner**), «Cargar más series» y los estados de carga, vacío y error. Con la **misma barra de filtros que `/peliculas`** (género, año de estreno y orden en la URL; capítulo 20.8), una cuadrícula con los resultados de `GET /api/series/search` (`useSeriesResults` en `hooks/useSeriesCatalog.ts`).
- **`/series/:id` (`SeriesDetailPage`):**
  - Cabecera con `FeaturedBanner` («Volver a series» encima, h1, sinopsis completa, «Empezar a ver», «Ver tráiler», «Mi lista» y, solo para ADMIN, «Editar»), centrada como la de una película, y ficha lateral junto a los episodios (ver 20.8 bis). La acción principal lleva al **primer episodio que tiene vídeo** (`firstWatchableEpisode`, con la misma validación que `WatchButton`) y **no aparece si ningún episodio tiene vídeo**. Su texto dice la verdad (`StartWatchingButton`): **«Empezar a ver»** solo si ese episodio es el primero de la serie (el primero de la primera temporada); si no, **«Ver T2:E3»** (`episodeCode`), porque un «Empezar a ver» que abre la segunda temporada engañaría. Nombres accesibles: «Empezar a ver Dark: T1:E1 …» y «Ver T2:E3 de Dark: El regreso» (distinto del «Ver T2:E3 El regreso» de la lista). **«Ver tráiler»** solo si la serie tiene tráiler: principal si no hay episodio que ver, secundaria si lo hay (21.4). Sin tráiler ni episodio con vídeo, un aviso según el rol (20.9).
  - **Selector de temporada** (`SeasonPicker`): son enlaces `?temporada=N` con `aria-current` y navegación con `replace`, no un `<select>` ni el patrón `tablist`. La temporada vive en la URL, así que se puede compartir y abrir en otra pestaña; con un `<select>`, en Windows cada flecha cambiaría la URL. Solo aparece con dos o más temporadas. Una temporada inválida o ausente muestra la primera (`resolveSeasonNumber`). «Temporada 2 · 8 episodios» está en una región `role="status"`, que anuncia el cambio sin mover el foco.
  - `EpisodeList`: una `<ol>` con un h3 «N. Título», la duración, la sinopsis si la hay y «Ver», que abre el vídeo validado con `getSafeVideoUrl` (nombre accesible «Ver T1:E3 Título»). **Sin vídeo (es opcional desde la `V6`), el episodio no tiene «Ver»**: la fila es solo texto, sin hueco ni botón desactivado (21.4). **Miniaturas (V16):** si algún episodio de la temporada tiene `imageUrl`, todos llevan una miniatura 16:9 (`aspect-video`, carga diferida, hueco reservado): la suya, si no el `backdropUrl` de la serie y si no el respaldo de `MoviePoster`, nunca la portada vertical; así las filas quedan alineadas. Si ninguno tiene imagen, la lista es solo texto, como antes.
  - Un 404 o un id mal formado muestran «Serie no encontrada» con un enlace a `/series`.
- **Portada:** la fila «Series» (`LatestSeriesRow`) va tras «Novedades» y pide las 12 más recientes en paralelo al catálogo. Mientras carga reserva su hueco con un esqueleto; si no hay series no aparece; si falla, lo dice con «Reintentar» sin tapar el resto.
- **Barra:** «Series» es un `NavLink` (también queda marcado en `/series/7`), igual que «Películas» (capítulo 20.8).
- **Buscador:**
  - Busca películas y series en paralelo (10 de cada) con **un solo `AbortController`**, y espera a las dos con `Promise.allSettled` para que la lista no crezca bajo el puntero.
  - Muestra dos grupos ARIA («listbox con opciones agrupadas»); las flechas recorren todo en el orden visual. Intro abre el modal (película) o navega a la página (serie).
  - Si una de las dos peticiones falla, se muestra la otra con una nota que lo explica.
- **«Mi lista»:**
  - `FavoritesContext` gestiona dos listas que se cargan juntas (`Promise.all`): si falla una, toda la lista muestra el error, porque enseñar media lista haría creer que se ha perdido la otra mitad.
  - `toggleSeries` sigue el mismo patrón optimista (409/404 = el servidor ya tiene el estado deseado). Los pendientes se identifican por `tipo:id`, para que la película 3 y la serie 3 no se confundan.
  - «Vaciar lista» envía siempre los dos `DELETE`, vacía en pantalla solo lo que el servidor confirmó y, si falla uno, dice qué se quitó y qué no.
  - La página tiene dos secciones con su propio estado vacío.

### 15 bis.6 Panel de administración

- **Pestaña «Series»** (`AdminSeriesPage`, `SeriesFormPage`). Funciona como la de películas y comparte con ella:
  - `hooks/useAdminSearchList`: búsqueda con debounce, cancelación y `?q=&page=` en la URL.
  - `hooks/useCatalogDelete`: borrado con confirmación, no optimista; un 404 se trata como «ya borrado».
  - En `pages/admin/`: `AdminRowActions`, `GenreCheckboxes`, `CoverPreview` y `formErrors`.
- **Listado:** las series vacías llevan la marca «Sin episodios · oculta para los usuarios», con icono y texto, no solo color. El diálogo de borrado dice cuántos episodios se borran con la serie.
- **Formulario:**
  - Valida con `lib/seriesValidation.ts`, que copia literalmente los mensajes del servidor, y no deja enviar hasta que cargan los géneros.
  - Campo **«Tráiler de YouTube (opcional)»** (`trailerUrl`): mismas reglas y mensajes que el de una película (`validateTrailerUrl`, 21.4); vacío se envía como `null`. La serie no tiene vídeo propio: los vídeos son de cada episodio.
  - **Al crear, lleva a la edición** de la serie nueva («Serie creada. Añade episodios para que sea visible»).
  - Al guardar cambios se queda en la página, porque debajo está la gestión de episodios.
  - La vuelta es «Volver al listado» o, si se llegó con «Editar» desde la página de la serie (`/series/:id`, solo ADMIN), «Volver a la serie» (validada por lista blanca con `getReturnTo`; ver 20.8 bis).
- **Episodios** (`SeriesEpisodesSection` + `EpisodeFormDialog`):
  - Están agrupados por temporada. Cada uno tiene las acciones «Editar episodio T1:E3 Título» y «Borrar episodio T1:E3 Título»; el código hace único el nombre accesible.
  - **Añadir y editar usan un único diálogo.** Al añadir, propone la última temporada y el número siguiente al más alto, y lo recalcula si cambias la temporada, salvo que ya hayas escrito el número a mano.
  - El 409 `EPISODE_ALREADY_EXISTS` aparece junto a «Temporada» y «Número», con el foco ahí.
  - **«URL del vídeo (opcional)»**: vacío = sin vídeo (`null`), y entonces el episodio se ve en la lista pero sin «Ver» (la ayuda del campo lo dice). Los tráileres no van aquí, sino en la serie.
  - **«URL de los subtítulos (opcional)»**: un `.vtt` por https, solo con vídeo (mismas reglas y mensajes que en la película, §15 ter.5).
  - **Tras cada cambio se vuelve a pedir la serie al servidor** (`onSeriesChange`): temporadas, recuentos y la marca de visibilidad son siempre los del servidor, nunca un cálculo local.
  - Los avisos dicen cuándo cambia la visibilidad: con el primer episodio, «ya es visible para los usuarios»; al borrar el último, «vuelve a estar oculta».

### 15 bis.7 Tests

| Qué | Dónde |
| :--- | :--- |
| Esquema (H2) | `FlywaySchemaIntegrationTest`, `SeriesRepositoryIntegrationTest` |
| Esquema y motor (PostgreSQL) | `PostgresSeriesSchemaIntegrationTest`, `PostgresSeriesCatalogIntegrationTest`, `PostgresBaselineAdoptionIntegrationTest` (V3 desde cero, adopción de una base antigua, SQLSTATE reales, `lower()` con İ/Σ, carreras reales entre transacciones) |
| API | `SeriesCatalogIntegrationTest`, `SeriesAdminIntegrationTest`, `SeriesFavoritesIntegrationTest`, `SeriesQaEdgeCasesIntegrationTest` (límites, visibilidad completa, concurrencia real en H2: 4 hilos × 5 rondas → una alta y tres 409) |
| Seguridad | `SeriesAuthorizationIntegrationTest` (reglas), `SeriesObjectLevelAuthorizationIntegrationTest` (IDOR y oculta = inexistente) |
| Frontend | Vitest de páginas, componentes, validación y panel; E2E `series.spec.ts` y `admin-series.spec.ts` (este en el proyecto `catalogo-mutable`). La siembra E2E crea 5 series, una sin episodios creada la última: si se colara en algún listado sería el banner, así que su ausencia se nota |

La prueba de mutación de `qa` confirmó que estos tests detectan si el detalle público deja de filtrar las series vacías o si un episodio se busca sin su serie.

---

## 15 ter. Reproductor integrado y «Seguir viendo»

StreamBox no aloja vídeos: cada película o episodio puede tener un `videoUrl` (opcional, V6). Desde noviembre de 2026, **si ese enlace es un archivo de vídeo directo, se ve dentro de la aplicación** y se guarda por dónde va cada usuario, para retomarlo («Reanudar») y para la fila «Seguir viendo» del inicio. Desde la V15 puede llevar **subtítulos** (§15 ter.5) y lo terminado **sigue contando como visto** aunque se vuelva a ver (§15 ter.6). Esquema en §5.4, «V14» y «V15». Desde la V16, el `poster` del `<video>` (lo que se ve mientras carga) es apaisado y sale de una **lista de candidatas** (`lib/titleImages.ts`, sin vacías ni repetidas): en una película, `[backdropUrl, imageUrl]`; en un episodio, `[su imageUrl, backdropUrl de la serie, portada de la serie]`. El atributo `poster` no avisa si la imagen falla, así que `hooks/useFirstLoadableImage.ts` (en `PlayerScreen`) usa la primera desde el primer pintado y la comprueba con `new Image()`: si da `error`, pasa a la siguiente (la última no se comprueba; una lista distinta, otro título u otro episodio, vuelve a empezar). Sin esto, un fondo roto dejaba el vídeo en negro hasta el primer fotograma (incidencia QA-V16-1). La comprobación hereda la política de *referrer* del documento, la misma que usa el `poster`, para que la segunda petición salga de la caché. Tests: `useFirstLoadableImage.test.tsx`, `WatchPage.poster.test.tsx` (con el `Image` falso de `src/test/fakeImage.ts`; jsdom nunca dispara `load` ni `error`) y `e2e/player-poster.spec.ts`.

### 15 ter.1 Decisiones (y por qué)

- **Solo archivos directos y por `https:`** (`.mp4`, `.webm`, `.ogg`, `.ogv`; `lib/playback.ts`, `getDirectVideoUrl`). Un `http:` (solo puede venir de filas antiguas: la API ya rechaza `http:` al guardar) se abre en otra pestaña: la CSP solo permite `media-src 'self' https:` y, en una página HTTPS, sería contenido mixto (revisión QA-2). Un enlace a una página (YouTube, Vimeo…) no se puede meter en un `<video>`: sigue abriéndose en otra pestaña, **sin progreso**, y la interfaz lo dice («Se ve fuera de StreamBox»). HLS (`.m3u8`) queda fuera porque fuera de Safari exige la librería `hls.js`, una dependencia nueva.
- **`<video>` nativo con sus controles**, sin `crossorigin` salvo que haya subtítulos (un servidor sin CORS no dejaría reproducir; ver §15 ter.5) y con `playsinline` (en iPhone, sin él, el vídeo salta a pantalla completa).
- **El progreso es un estado, no un historial:** una fila por usuario y título, que gana el último guardado. Por eso guardar es un `PUT` idempotente.
- **«Terminado» = posición ≥ 95 % de la duración** (los créditos). Lo terminado sale de «Seguir viendo» y, al volver a abrirlo, empieza desde el principio.
- **Privacidad:** el vídeo lo sirve otro servidor, así que ese servidor ve la IP del usuario y, por la cabecera `Referer`, el origen de StreamBox (solo el origen, sin la ruta: `Referrer-Policy: strict-origin-when-cross-origin`), igual que con las portadas externas. La CSP de nginx lo permite expresamente con `media-src 'self' https:` (§4.6), y la prueba de humo de `ci.yml` falla si alguien lo quita.

### 15 ter.2 API

Todo cuelga de `/api/users/me` y usa el id **del token** (no hay ninguna ruta con el id de otro usuario, así que no hay IDOR posible). Cae en `anyRequest().authenticated()` y las escrituras exigen `X-Requested-With` (403 `CSRF_REJECTED`), como el resto. `WatchProgressController` y `ContinueWatchingController` → `WatchProgressService` → `WatchProgressRepository` (`JdbcClient`, sin entidades).

| Petición | Respuesta |
| :--- | :--- |
| `PUT /progress/movies/{id}` y `/progress/episodes/{id}` con `{ "positionSeconds", "durationSeconds" }` | 204. 400 `VALIDATION_ERROR` (enteros, posición ≥ 0, duración 1–86400, posición ≤ duración: `validation/PositionWithinDuration`) o `MALFORMED_REQUEST`; 404 si el título no existe; **409 `NO_VIDEO_AVAILABLE`** si no tiene vídeo |
| `GET` de las mismas rutas | 200 `{ positionSeconds, durationSeconds, finished, watched, updatedAt }` (`finished`: la posición **actual** llega al 95 %; `watched`: lo terminó **alguna vez**, §15 ter.6); **204 si aún no se ha empezado** (el título existe: no es un error); 404 si no existe |
| `GET /progress/series/{seriesId}` | 200 con el progreso de cada episodio empezado; 404 si la serie no existe **o no tiene episodios** (indistinguibles, §15 bis.3) |
| `GET /continue-watching?limit=` | 200 con la fila (1–24, por defecto 10): `type` `MOVIE`/`EPISODE`, `id`, `title`, `imageUrl`, temporada y episodio, `seriesId`/`seriesTitle`, posición y duración (**nulas** si es el siguiente episodio y aún no tiene progreso propio a medias), `upNext` y fecha |
| `DELETE /continue-watching/movies/{id}` y `/continue-watching/series/{id}` | 204 **siempre**, exista o no (como quitar un «me gusta»: el resultado pedido ya se cumple y no revela qué series ocultas existen). El de series borra el progreso de **todos** sus episodios. Como borra el progreso, también lo quita del historial y de las cifras |
| `GET /watch-history?limit=` | 200 «Vistos recientemente» (1–24, por defecto 12; fuera de rango 400 `VALIDATION_ERROR`): una entrada por película y **una por serie** (su último episodio tocado), terminadas o no y **con o sin vídeo** (es historial), con `finished` y `watched`. `WatchHistoryController` → `WatchProgressService.getWatchHistory` → `findWatchHistory` (`UNION ALL` + `ROW_NUMBER`, registro `WatchHistoryItem`) |
| `GET /watch-stats` | 200 `{ finishedMovies, finishedEpisodes, watchedSeconds }` (`long`): **vistos alguna vez** (`finished_at` no nulo, V15); `watchedSeconds` suma, por título, la duración si se vio y la posición si no. Es una **estimación**: no cuenta lo que se vuelve a ver ni lo que se rebobina. Volver a ver algo ya **no** lo desmarca ni baja las cifras (§15 ter.6). `getWatchStats`: un agregado por tabla con `CROSS JOIN` y suma en `BIGINT` |

- **«Seguir viendo» es una sola consulta** (`findContinueWatching`): un `UNION ALL` de películas sin terminar y series, solo títulos **con vídeo** (un título al que el administrador le quita el vídeo desaparece de la fila), ordenado por `updated_at` desc, ya con los datos de la tarjeta (título, portada, serie): no hay N+1.
- **La tarjeta de cada serie** (revisión QA-4, criterio elegido por el autor, el de las plataformas grandes): el **último episodio que tocó** el usuario (`ROW_NUMBER() OVER (PARTITION BY series_id ORDER BY updated_at DESC, episode_id DESC)` entre sus progresos de episodios con vídeo, terminados o no). Si está a medias, ese, con `upNext: false`. Si lo terminó, **el siguiente con vídeo** en orden de temporada y número (puede ser de otra temporada; una subconsulta `FETCH FIRST 1 ROW ONLY` sobre el índice único `uk_episodes_series_season_episode`, solo para las series cuyo último tocado está terminado), con `upNext: true` y su progreso propio solo si lo tiene a medias. Sin siguiente, la serie no sale. La fecha y el orden son los del episodio tocado. Antes la consulta descartaba los terminados y la tarjeta proponía el episodio a medias más reciente, mientras la página de la serie proponía otro: 1x01 a medias y 1x02 terminado daban «T1:E1» en la tarjeta y «T1:E3» en la serie. Ahora las dos usan el mismo criterio (`seriesWatchTarget` en el frontend), **también al empatar**: el servidor desempata por `episode_id` desc y el cliente por `episodeId` desc, y `WatchProgressService` guarda `updated_at` **truncado a milisegundos**, porque el cliente ordena con `Date.parse` (milisegundos) y PostgreSQL guarda microsegundos: dos guardados en el mismo milisegundo empatarían en un lado y no en el otro.
- **Coste del guardado** (la petición más frecuente mientras alguien ve algo): el filtro JWT lee el usuario, una consulta de existencia (`existsByIdAndVideoUrlIsNotNull`) y un `UPDATE`; el `INSERT` solo la primera vez. Distinguir el 404 del 409 cuesta otra consulta, pero solo en el camino del error.
- **Carrera con un borrado:** si el título se borra entre la comprobación y el `INSERT`, la clave ajena lo rechaza y se responde el mismo 404. Para eso `SqlStates.isForeignKeyViolation` mira también el mensaje del *driver*: con `JdbcClient`, Hibernate no rellena el nombre de la restricción, y sin ese arreglo una cuenta borrada a mitad de un guardado daba un falso «Película no encontrada».
- **Sin límite de frecuencia propio:** la revisión de `security` lo aceptó igual que en los «me gusta» (cada petición cuesta poco y exige sesión). Si hiciera falta, la opción es un `limit_req` genérico en nginx.

### 15 ter.3 Frontend

- **Rutas:** `/ver/peliculas/:id` y `/ver/series/:seriesId/episodios/:episodeId` (`pages/WatchPage.tsx`), detrás de `RequireAuth`. `components/player/PlayerShell` pone la cabecera («Volver» y Escape). **«Volver» solo hace «Atrás» si hay una pantalla de StreamBox detrás**; si no, va a la página del título con `replace`. Lo sabe `context/InAppHistoryContext.tsx` (`InAppHistoryProvider`, dentro del `BrowserRouter`): en cada cambio de ruta cuenta las pantallas propias detrás de cada entrada (`location.key`): un `PUSH` suma una, un `REPLACE` hereda las de la entrada sustituida, y un `POP` desconocido (carga inicial o recarga) cuenta 0. Antes se decidía con `location.key !== 'default'`, y tras «Ver el siguiente» (que navega con `replace`) en un episodio abierto desde un enlace, «Volver» sacaba de la aplicación (revisión QA-1). No se usa `history.state.idx`, que es un detalle interno de `BrowserRouter` y no existe en el `MemoryRouter` de los tests. `PlayerScreen` pinta el `<video>`. Cada estado tiene un único `<h1>` y una salida: cargando, no encontrado, error con «Reintentar», sin vídeo que se vea aquí (a un ADMIN, además, «Editar») y el reproductor. `html:has([data-player-screen])` pinta el fondo de negro, porque `scrollbar-gutter: stable` dejaba una franja gris junto al vídeo.
- **Desde dónde empieza:** la página espera a tener el progreso (`hooks/useWatchProgress.ts`) antes de montar el vídeo. Reanuda si hay más de 5 s vistos y no está terminado. El aviso «Sigues por 0:14» solo aparece **cuando el salto ha llegado de verdad** (`seeked`): si el servidor del vídeo no admite peticiones `Range`, Chromium ignora el salto sin dar error y el aviso mentiría. Sin ningún gesto en la visita (`navigator.userActivation.hasBeenActive === false`, p. ej. una dirección pegada), no intenta reproducir solo: el vídeo espera en pausa.
- **Cuándo se guarda** (`hooks/useProgressSaver.ts`): cada 15 s mientras se reproduce y solo si la posición cambió; al pausar; 1 s después del último salto con la barra (arrastrarla no manda una petición por cada punto); al terminar; al salir de la página, y al ocultarla (`visibilitychange`/`pagehide`). **Nada antes de 10 s de reproducción real** (abrir un vídeo por error no lo mete en «Seguir viendo»; los saltos no cuentan como tiempo visto). Tras un 400, 403, 404 o 409 deja de guardar: repetirlo daría lo mismo. **Tras un 429 con `Retry-After`** (límite de escrituras personales, 11.5) no envía nada hasta que pasa la espera (`notBefore`, medido con `performance.now()`). Ni el guardado periódico, ni la pausa, ni el salto, ni el de salida, y sin avisar: el primer guardado después manda la posición de ese momento. El guardado de salida dentro de la espera se pierde a propósito: no se puede aplazar (la página se cierra), y uno retrasado podría pisar el de una visita posterior. Como mucho se pierden los segundos desde el último guardado. Sin `Retry-After`, se reintenta en el siguiente guardado, como antes. **Si no se pudo leer el progreso** (500, red), el vídeo empieza desde 0 y **no se guarda nada en esa visita**, y el pie lo dice: sin saber qué había guardado, escribir encima podía cambiar 1:20:00 por 0:12 (revisión QA-3). La decisión de desde dónde empezar y si se guarda la toma `usePlayerStart` (`WatchPage.tsx`) **una vez por título**: si la consulta se repite sola después (al volver a la pestaña), no desmonta el vídeo ni cambia de opinión.
- **Guardar al salir:** `fetch` con `keepalive` **a través de `apiFetch`**. Ni `sendBeacon` ni `fetchLater()`: ninguno de los dos manda la cabecera `X-Requested-With`, así que el servidor los rechazaría como CSRF, y tampoco renuevan la sesión.
- **«Seguir viendo»** (`components/ContinueWatchingRow.tsx`): la primera fila del inicio, **solo si hay algo** (vacía no se pinta; si falla, un aviso con «Reintentar»). Cada tarjeta lleva directamente al reproductor, con la barra de lo visto y «Quedan 34 min» (o «T1:E2 · Quedan 34 min»). La de un siguiente episodio sin progreso (`upNext`) dice «T1:E3 · Siguiente episodio», con la barra vacía (todas las tarjetas miden lo mismo) y nombre «Ver Dark T1:E3 · Siguiente episodio». El verbo sigue la regla de los 5 s: «Reanudar» solo con 5 s o más (`isResumablePosition`); si no, «Ver», porque el reproductor empezará por el principio. «Quitar» es un botón hermano del enlace (un botón dentro de un enlace no es HTML válido), visible siempre en pantallas táctiles y, con ratón, al pasar por la tarjeta o con el foco. Al quitar, la tarjeta desaparece al momento (actualización optimista), el foco pasa a la siguiente y un aviso lo confirma.
- **«Reanudar» y barras:** la ficha de una película dice «Reanudar» si hay progreso, y el «Ver ahora» del banner del inicio lleva al reproductor, que reanuda solo; la de una serie lleva al **último episodio que tocó el usuario** (`seriesWatchTarget`: si está a medias, «Reanudar T1:E3»; si lo terminó, el siguiente con vídeo, «Reanudar» si ese ya tiene progreso propio a medias y «Ver» si no; si no hay siguiente, el primero con vídeo, con el texto que diga su propio progreso: «Reanudar», «Volver a ver» si está visto entero —modo `rewatch`— o «Empezar a ver»; sin progreso, el primero). Es el mismo criterio que la tarjeta de «Seguir viendo» y cada episodio de la lista muestra su barra (`components/WatchProgressBar.tsx`, con su valor legible para lectores de pantalla). Al terminar un episodio se ofrece «Ver el siguiente», que **sustituye** al actual en el historial (`WatchButton` con `replace`): así «Volver» lleva a la serie y no al episodio ya terminado.
- **Caché:** las claves `progress` de `lib/queryKeys.ts`. Tras guardar se escribe el progreso del título en la caché y se descarta «Seguir viendo»; un cambio en películas o series (`keysAffectedBy`) invalida todo `progress`, y `queryClient.clear()` lo borra en cada cambio de sesión (§19.3).

### 15 ter.4 Tests

| Qué | Dónde |
| :--- | :--- |
| Esquema y consultas | `FlywaySchemaIntegrationTest`, `WatchProgressRepositoryIntegrationTest` y `PostgresWatchProgressIntegrationTest` (los mismos casos, `WatchProgressQueryContract`) |
| API | `WatchProgressIntegrationTest`, `WatchProgressQaEdgeCasesIntegrationTest` (cuerpos raros, 415/405, `HEAD`, fronteras del 95 %, propiedad), `WatchProgressRequestValidationTest`, `postgres/PostgresWatchProgressApiIntegrationTest`, `SqlStatesTest` |
| Subtítulos y «visto» (V15) | `SubtitlesUrlValidationTest`, `SubtitlesUrlIntegrationTest`, `WatchedAtMigrationH2Test` / `PostgresWatchedAtMigrationIntegrationTest`, `WatchProgressTest` y los casos V15 de `WatchProgressQueryContract`. **Paridad cliente/servidor de la regla `.vtt`:** un catálogo común de 44 casos (`frontend/src/test/subtitlesUrlCases.json`) que leen `SubtitlesUrlParityContractTest` (JUnit) y `src/lib/subtitlesUrl.parity.test.ts` (Vitest), como el de los tráileres. Frontend: `WatchPage.subtitles.test.tsx` (pista, `crossOrigin` solo con pista, montaje sin CORS solo antes de `loadedmetadata`, error de la pista) |
| E2E de la V15 | `e2e/player-subtitles.spec.ts` (pista cargada con CORS; vídeo sin CORS → sin `crossorigin`, aviso y «Sigues por…»; `.vtt` 404 con la pista del ADMIN), `e2e/rewatch.spec.ts` (volver a ver película y episodio: «Visto», cifras que no bajan, «Quitar» lo borra todo) y los recorridos del panel en `admin-peliculas.spec.ts`/`admin-series.spec.ts`. Ojo: si una respuesta interceptada no lleva `Access-Control-Allow-Origin`, Playwright la añade solo; el servidor «sin CORS» de mentira autoriza a otro origen |
| Frontend | Vitest de `lib/playback`, `useProgressSaver` (con `src/test/fakeVideo.ts`, un `<video>` falso que lanza `seeking`/`seeked` y puede no admitir saltos), `WatchPage`, `ContinueWatchingRow`, `WatchProgressBar`, `context/InAppHistoryContext` y las fichas, más los `*.qa.test.ts(x)` de la revisión de `qa` |
| E2E | `e2e/player.spec.ts`: reproducir, guardar, recargar con «Reanudar», reanudar desde «Seguir viendo», quitar, que menos de 10 s no se guarden, el caso del episodio, que al terminar un episodio la tarjeta y la serie proponen el siguiente («Ver T1:E2») y que «Volver» tras «Ver el siguiente» en una pestaña nueva lleve a la serie (QA-1). No toca el catálogo compartido: solo en su página intercepta `GET /api/movies|series/{id}` y cambia el `videoUrl` por `e2e/fixtures/clip.webm` (7 KB, generado con `e2e/fixtures/generar-video.mjs` y servido con soporte de `Range`). El backend guarda de verdad, porque solo exige que el título tenga algún vídeo |

### 15 ter.5 Subtítulos (WebVTT)

WCAG 1.2.2 pide subtítulos en los vídeos con sonido. Cada película y cada episodio puede tener **una** URL de subtítulos en español (`subtitlesUrl`, V15). Varios idiomas serían una tabla `subtitles(título, idioma, url)`; hoy no hace falta (YAGNI).

- **Reglas de la API** (`validation/WebVttUrl` y `validation/SubtitlesRequireVideo`, sobre la interfaz `VideoWithSubtitles` que implementan `MovieRequest` y `EpisodeRequest`), un solo error por campo y en este orden:
  1. Más de 500 caracteres → «La URL de los subtítulos no puede superar los 500 caracteres».
  2. Formato: la misma regla https que el vídeo (`HttpsUrlValidator.isHttpsUrl`) **y** el texto anterior al primer `?` o `#`, en minúsculas, termina en `.vtt` → «Los subtítulos deben ser un archivo .vtt (WebVTT) con una URL que empiece por https://». Se mira el texto y no `URI.getPath()` para que el servidor y el cliente (`hasVttPath` en `lib/movieValidation.ts`) den lo mismo en todos los casos (`https://cdn.example.vtt` vale en los dos). Las URL firmadas (`…/es.vtt?firma=…`) valen.
  3. Subtítulos válidos sin vídeo → «Los subtítulos necesitan un vídeo: indica también la URL del vídeo», **en el campo `subtitlesUrl`** (restricción de clase con `addPropertyNode`). Si el vídeo trae texto pero inválido, solo sale el error del vídeo.
  - En blanco = sin subtítulos (`null`); en un `PUT`, omitirlos los borra. Los `CHECK` de la V15 son la red de seguridad: sin `@SubtitlesRequireVideo`, cuatro tests de integración pasaban de 400 a 500 (comprobado quitándola a propósito).
- **Reproductor** (`PlayerScreen`): `<track kind="subtitles" srcLang="es" label="Español">`, desactivado por defecto; el botón de subtítulos es el de los controles nativos. `getSubtitlesUrl` (`lib/playback.ts`) solo admite `https:` sin credenciales.
- **El detalle de CORS (para la entrevista).** Un `<track>` de otro origen **solo se carga si el `<video>` lleva `crossorigin`**: sin él, el navegador lo pide en modo `no-cors` y no puede leerlo. Pero con `crossorigin="anonymous"` **el propio vídeo también exige CORS**, y un servidor de vídeo sin la cabecera `Access-Control-Allow-Origin` dejaría de reproducir. Por eso:
  - `crossOrigin` solo se pone cuando hay pista (se decide al montar el `<video>`, junto a su `key`; no se cambia en un elemento vivo);
  - si el vídeo falla con `crossOrigin` **antes de `loadedmetadata`** (un rechazo por CORS siempre llega antes, porque el navegador no puede leer la respuesta), se vuelve a montar **una sola vez** sin `crossOrigin` ni pista (sin pasar por la pantalla de error, conservando el punto de inicio y el guardado del progreso) y el pie avisa: «No se han podido cargar los subtítulos: el vídeo sigue sin ellos.» (a un ADMIN, además: «Comprueba su URL en el panel y que los servidores del vídeo y de los subtítulos permitan CORS.»). Si vuelve a fallar, es el error normal del vídeo. `MediaError` no distingue CORS de otros fallos, así que la regla es «falló con CORS antes de los metadatos → un intento sin él». Un fallo **después** de los metadatos (un corte de red a mitad) es el error normal con «Reintentar», que vuelve a intentarlo **con** pista: los subtítulos no habían fallado y decir lo contrario sería falso (revisión de `qa`, BAJA-3). Límite conocido: un CDN que diera CORS en la primera respuesta y no en las peticiones `Range` posteriores fallaría después de los metadatos y se vería el error normal;
  - si falla solo la pista (404, no es WebVTT, sin CORS), se escucha el `error` **en el propio `<track>`** (no burbujea hasta el `<video>`), se quita y el vídeo sigue con el mismo aviso;
  - los subtítulos nunca rompen ni retrasan el vídeo.
- **Seguridad** (revisión de `security`): la CSP no cambia, porque `<track>` lo gobierna `media-src 'self' https:` y no `connect-src` (que sigue en `'self'`). `crossorigin="anonymous"` no manda cookies ni credenciales a terceros (manda menos que el modo por defecto). El contenido de un VTT se pinta como texto en el *shadow tree* del navegador: no crea HTML ni ejecuta scripts. **Para el futuro:** si se añadiera `Cross-Origin-Embedder-Policy: require-corp`, la recarga sin CORS solo funcionaría si el servidor del vídeo envía `Cross-Origin-Resource-Policy`.
- **Panel:** campo «URL de los subtítulos (opcional)» debajo del vídeo, en la película y en el episodio, con la ayuda «Archivo WebVTT (.vtt) en español por https://. Solo en el reproductor de StreamBox (vídeo .mp4, .webm, .ogg u .ogv). Ambos servidores deben permitir CORS; si no, el vídeo irá sin ellos.» (un test comprueba que nombra exactamente las extensiones de `DIRECT_VIDEO_EXTENSIONS`)

**Catálogo de demostración** (`docs/catalogo-demostracion.sql`, opcional; ver `docs/demo/README.md`): tres películas libres de la Blender Foundation con vídeo de Wikimedia Commons (la única fuente comprobada que da `Range` **y** CORS: el servidor oficial de Blender y archive.org no envían CORS y el bucket de Google ya no es público) y subtítulos convertidos a WebVTT en `docs/demo/subtitulos/`, servidos por jsDelivr desde el repositorio público. Los carteles son portadas locales en WebP (`public/covers/`): el PNG de Wikimedia de Tears of Steel pesaba 674 KB y acabaría en el banner del inicio. El script es idempotente, crea los géneros que falten y no toca nada existente; `DemoCatalogScriptContract` lo ejecuta contra el esquema real en H2 y en PostgreSQL y comprueba que cada fila pasa la validación de la API, así que una migración que lo rompa hace fallar la suite.

### 15 ter.6 «Visto» no se pierde al volver a verlo

Antes de la V15, la fila de progreso solo guardaba el último punto: reabrir una película vista y parar en el minuto 2 la dejaba «a medias», fuera de «Películas vistas» y con el tiempo visto rebajado. Ahora hay **dos conceptos y dos campos**:

| Campo | Significa | Lo usan |
| :--- | :--- | :--- |
| `finished` | La posición **actual** llega al 95 % | «Volver a ver» (empezar de cero), «Seguir viendo», el siguiente episodio (`seriesWatchTarget`, QA-4) |
| `watched` | Lo terminó **alguna vez** (`finished_at` no nulo) | La marca «Visto», «Vistos recientemente» y las cifras del perfil |

- `watched` lo calcula el servidor: el cliente no puede fijarlo (`WatchProgressRequest` no cambia).
- **Interfaz:** algo visto que se está volviendo a ver dice «Visto · Quedan 12 min» (lista de episodios y cabecera de la película), con la barra en la posición actual y el botón «Reanudar»; en «Vistos recientemente», «✓ Visto» y debajo «Quedan 34 min». En la caché del cliente, `watched` nunca pasa de `true` a `false` al guardar (`useProgressSaver`).
- **Quitar de «Seguir viendo»** sigue borrando la fila: también se pierde `watched` (el aviso ya lo dice: «… ni en lo que has visto…»).

---

## 16. Gestión de errores

### 16.1 El formato común

Todos los errores de la API, vengan de donde vengan, tienen la misma forma (`dto/ErrorResponse`):

```json
{
  "timestamp": "2026-10-02T10:15:30.123Z",
  "status": 400,
  "error": "Bad Request",
  "code": "VALIDATION_ERROR",
  "message": "Los datos proporcionados no son válidos",
  "path": "/api/movies",
  "validationErrors": { "title": "El título es obligatorio", "releaseYear": "El año debe estar entre 1888 y 2100" }
}
```

`validationErrors` solo aparece en errores de validación, y **`remainingAttempts`** solo en el 401 de un login fallido (capítulo 11). `@JsonInclude(NON_NULL)` omite los campos nulos, así que en el resto de errores no aparecen.

**El campo importante para los clientes es `code`**, no `message`: el mensaje es para mostrar al usuario y puede cambiar; el código es un contrato estable.

### 16.2 Códigos de error (`dto/ErrorCode`)

| `code` | HTTP | Cuándo |
| :--- | :--- | :--- |
| `VALIDATION_ERROR` | 400 | `@Valid` falla, parámetro mal formado, `sort`/`direction`/`page` no permitidos |
| `MALFORMED_REQUEST` | 400 | JSON mal escrito o con un valor de otro tipo (número en un texto, texto o decimal en un número: no se convierten; capítulo 13.3) |
| `INVALID_CREDENTIALS` | 401 | Login incorrecto (con `remainingAttempts`; incluye, con la misma respuesta, la contraseña correcta de una cuenta que aún no ha confirmado su correo: capítulo 10.4, punto 6), y también 401 por falta de token o token de acceso caducado. Ya no existe `EMAIL_NOT_VERIFIED` (403): delataba qué emails tienen cuenta |
| `SESSION_EXPIRED` | 401 | `POST /api/auth/refresh` sin una sesión renovable válida (también si la cuenta está pendiente de confirmar el correo): hay que volver a iniciar sesión (capítulo 10.4 bis) |
| `ACCESS_DENIED` | 403 | Autenticado sin el rol necesario |
| `CSRF_REJECTED` | 403 | Petición no segura (POST/PUT/PATCH/DELETE) autenticada por cookie sin la cabecera `X-Requested-With: StreamBox`; refresh y logout la exigen **siempre**, también con Bearer |
| `RESOURCE_NOT_FOUND` | 404 | Película, género o usuario inexistente; ruta inexistente |
| `MOVIE_NOT_IN_FAVORITES` | 404 | Quitar de la lista algo que no estaba |
| `SERIES_NOT_IN_FAVORITES` | 404 | Quitar de la lista una serie (visible) que no estaba |
| `SERIES_ALREADY_IN_FAVORITES` | 409 | Añadir a la lista una serie que ya estaba |
| `EPISODE_ALREADY_EXISTS` | 409 | Crear o mover un episodio a una temporada y número ya ocupados («Ya existe el episodio N de la temporada T») |
| `METHOD_NOT_ALLOWED` | 405 | Método HTTP no soportado en esa ruta |
| `UNSUPPORTED_MEDIA_TYPE` | 415 | Cuerpo que no es JSON (también YAML, formulario o multipart) |
| `NOT_ACCEPTABLE` | 406 | La cabecera `Accept` pide un formato que la API no da (solo responde en JSON) |
| `INVALID_VERIFICATION_TOKEN` | 400 | `POST /api/auth/email-verification` con un token que no existe, caducó, ya se usó (o se invalidó al pedir otro correo) o no tiene formato de token; mismo mensaje en todos los casos (capítulo 10.5) |
| `INVALID_RESET_TOKEN` | 400 | `POST /api/auth/password-reset/confirm` con un token que no existe, caducó, ya se usó (o se invalidó al pedir otro enlace) o no tiene formato de token; mismo mensaje en todos los casos, la contraseña no cambia y hay que pedir otro enlace. Una contraseña nueva que no cumple la política es otro error (`VALIDATION_ERROR` en `newPassword`) y no gasta el token (capítulo 10.6) |
| `USER_ALREADY_EXISTS` | 409 | Registro con un nombre de usuario en uso (nunca por el email: el registro responde 202 exista o no; capítulo 10.5) o cambio de nombre a uno ocupado |
| `MOVIE_ALREADY_IN_FAVORITES` | 409 | Añadir a la lista algo que ya estaba |
| `AMBIGUOUS_TITLE` | 409 | Varias películas con el mismo título en `/by-title` |
| `GENRE_ALREADY_EXISTS` | 409 | Crear o renombrar un género con un nombre que ya tiene otro (sin distinguir mayúsculas) |
| `GENRE_IN_USE` | 409 | Borrar un género que tiene asignado alguna película o serie (el mensaje dice cuántas: «lo usan 3 películas y 2 series») |
| `RATE_LIMIT_EXCEEDED` | 429 | Límite por IP de login, registro, refresh, confirmación del correo, reenvío o «He olvidado mi contraseña» (pedir el enlace y confirmar), con `Retry-After` |
| `ACCOUNT_LOCKED` | 429 | Cuenta bloqueada por demasiados logins fallidos: el fallo que agota los intentos y cualquier intento durante el bloqueo (con `Retry-After`) |
| `INTERNAL_ERROR` | 500 | Cualquier error no previsto, incluida una violación de integridad de la base de datos que ningún servicio tradujo (capítulo 16.3) |

### 16.3 Cómo funciona `GlobalExceptionHandler`

`…/exception/GlobalExceptionHandler.java` está anotado con `@RestControllerAdvice`: Spring lo consulta cada vez que un controlador (o algo que este llama) lanza una excepción. Cada método `@ExceptionHandler(X.class)` atiende un tipo de excepción y construye la respuesta.

Tiene tres bloques:

1. **Excepciones de dominio** (las nuestras). Los servicios lanzan excepciones con significado (`MovieNotFoundException`, `UserAlreadyExistsException`…) y el manejador decide su código HTTP. Así los servicios no saben nada de HTTP.
   - **Jerarquía**: `MovieNotFoundException`, `GenreNotFoundException`, `UserNotFoundException`, `SeriesNotFoundException`, `EpisodeNotFoundException`, `MovieNotInFavoritesException` y `SeriesNotInFavoritesException` heredan de `ResourceNotFoundException`. Un solo manejador atiende todos los 404, y una excepción nueva «no encontrado» funciona sin tocar el manejador. (`MovieNotInFavoritesException` y `SeriesNotInFavoritesException` tienen su propio manejador para darle un código más específico; Spring siempre elige el manejador más concreto.)
2. **Excepciones estándar de Spring MVC.** La clase **hereda de `ResponseEntityExceptionHandler`**, que ya sabe convertir cada error del framework en su código correcto (404 ruta inexistente, 405, 415, JSON ilegible…). Se sobrescriben sus métodos solo para cambiar el **formato** a `ErrorResponse`. Sin esta herencia, el manejador genérico de `Exception` capturaría todo eso y lo convertiría en 500.
3. **El último recurso** (`@ExceptionHandler(Exception.class)`): cualquier error no previsto se registra en el log **con su traza completa** y el cliente recibe un mensaje genérico. **Nunca se devuelve el mensaje de una excepción del framework**, porque puede revelar nombres de clases, tablas o rutas internas.

**Violaciones de integridad sin traducir (`handleDataIntegrityViolation`): 500 y log.** Las violaciones que pueden ocurrir con datos correctos las traduce **cada servicio** a su excepción de dominio, mirando el `SQLSTATE` y, si hace falta, el nombre de la restricción: nombre o email repetido en una carrera (`USER_ALREADY_EXISTS`), género repetido o en uso (`GENRE_ALREADY_EXISTS`, `GENRE_IN_USE`), episodio repetido (`EPISODE_ALREADY_EXISTS`), favorito repetido, o algo borrado entre la comprobación y la escritura (404). Una `DataIntegrityViolationException` que llega al manejador es, por tanto, algo que nadie esperaba: una validación que falta o un fallo de programación. Se responde **500 `INTERNAL_ERROR`** con el mensaje genérico y se escribe una línea **`ERROR`** con el método, la ruta, el `SQLSTATE`, el nombre de la restricción y la primera línea de nuestro código en la traza (el «origen»).

- *Por qué (auditoría de octubre de 2026):* antes respondía un **409 `DATA_INTEGRITY_VIOLATION`** («conflicto con datos existentes») a **cualquier** violación y **no dejaba nada en el log**. Culpaba al cliente de un conflicto que no existía (así se ocultó el NUL del capítulo 13.3) y nadie se enteraba del fallo, aunque los servicios dijeran en sus comentarios que lo inesperado «acaba en un 500 y en el log». El código `DATA_INTEGRITY_VIOLATION` se retiró de `ErrorCode` (ningún cliente lo usaba).
- **Sin datos personales en el log.** A diferencia del último recurso, **no se adjunta la excepción**: su mensaje y los de sus causas llevan el SQL y los valores de la fila (en PostgreSQL, `Detail: Key (email)=(ana@...) already exists`; en H2, el texto de la restricción sigue con los valores). Por eso solo se registran el `SQLSTATE`, el nombre recortado de la restricción y el origen, y la ruta sin la consulta. **Hibernate también lo escribía por su cuenta**: en cada error de JDBC, antes de que el servicio lo traduzca, registraba en `WARN` (categoría `org.hibernate.orm.jdbc.error`) el mensaje de la base, con el email. Pasaba en cada carrera de registro, también en las que acaban en el 409 correcto. `application.properties` apaga esa categoría (`logging.level.org.hibernate.orm.jdbc.error=OFF`) para todos los perfiles (capítulo 17.3).
- Antes de cambiarlo se revisó qué casos dependían de aquel 409: el registro simultáneo (capítulo 10.5) y el género borrado a medio guardar una película o serie (capítulo 14.4) se traducen ahora en su servicio; los demás ya lo estaban. Tests: `GlobalExceptionHandlerDataIntegrityTest` (respuesta, línea de log y ausencia del email) e `IntegrityViolationTranslationIntegrationTest`.

**Los errores salen siempre en JSON, pida lo que pida el cliente.** Cada respuesta de `GlobalExceptionHandler` fija `Content-Type: application/json` (método `jsonError`). Con un tipo concreto ya puesto, Spring no negocia con el `Accept` (la RFC 9110 permite ignorarlo). Antes, un cliente con un token válido y `Accept: application/yaml`, `application/xml` o `text/html` que provocaba un 404 o un 400 recibía un **401 falso**: el `ErrorResponse` no se podía escribir en ese formato, Spring acababa en `sendError`, Tomcat reenviaba la petición a `/error` y ese reenvío llega sin autenticar. MockMvc no hace ese reenvío, así que solo lo detecta un test con Tomcat real (`ErrorResponseAlwaysJsonTomcatIntegrationTest`). Lección: **lo que pasa tras un `sendError` solo se ve con el servidor de verdad.**

Lo que no pasa por `GlobalExceptionHandler` (un `sendError`, una excepción en un filtro, una URL que rechaza el cortafuegos) lo responden `ApiErrorController` y `JsonRequestRejectedHandler` con el **mismo formato** y la misma tabla de códigos (capítulo 9.5). Así, el cliente recibe un `ErrorResponse` venga de donde venga el error.

**Los 401 y 403 no pasan por aquí** (capítulo 9.4): los genera Spring Security antes de llegar a los controladores.

---

## 17. Actuator, Swagger y logs

### 17.1 Actuator (comprobaciones de salud)

Spring Boot Actuator expone endpoints de operación. Solo se exponen dos:

| Endpoint | Acceso | Para qué |
| :--- | :--- | :--- |
| `/actuator/health` | Público | `{"status":"UP"}` o `DOWN`. Incluye la conexión a la base de datos. **Sin detalles** (`show-details=never`), para no revelar qué tecnologías se usan |
| `/actuator/health/liveness` | Público | «El proceso está vivo» (para que Docker/Kubernetes lo reinicien si no) |
| `/actuator/health/readiness` | Público | «Puede recibir tráfico» (base de datos lista) |
| `/actuator/info` | Con token | Información de la aplicación |

En Docker, el `HEALTHCHECK` del contenedor del backend usa `/actuator/health/readiness`. nginx **no publica `/actuator`**: desde fuera solo se llega a `/api/` (capítulo 4.6).

El resto (`env`, `beans`, `heapdump`…) **no se exponen**: algunos mostrarían variables de entorno y secretos.

### 17.2 Swagger / OpenAPI

`springdoc` genera la documentación interactiva a partir de las anotaciones `@Operation` y `@ApiResponses` de los controladores. Está en `http://localhost:8080/swagger-ui.html` (solo en `dev`).

`config/OpenApiConfig` define el título y el esquema de seguridad `bearerAuth`: en Swagger, pulsas «Authorize», pegas un token y todas las peticiones lo llevan. Como el login entrega el JWT en una cookie HttpOnly (204, sin cuerpo), el token hay que copiarlo del valor de la cookie `streambox_token` en las herramientas del navegador; con `Bearer` no se exige `X-Requested-With`. Los controladores con `@SecurityRequirement(name = "bearerAuth")` muestran el candado. Además, `OpenApiConfig` declara un segundo esquema, **`cookieAuth`** (`apiKey` en la cookie `streambox_token`), que es la autenticación real del navegador, y `config/CookieAuthOperationCustomizer` hace que cada operación autenticada acepte **cualquiera de los dos** y documenta en las no seguras (POST/PUT/PATCH/DELETE) el 403 `CSRF_REJECTED` de la defensa CSRF; login y registro no lo llevan. Swagger UI no puede fijar la cookie, así que para probar desde ahí sigue usándose `bearerAuth`. La especificación versionada (`docs/api/openapi.yaml`) y la colección de Postman (`docs/api/postman/`, verificada con Newman: 170 peticiones y 355 aserciones, incluidos el registro con verificación del correo y «He olvidado mi contraseña» —leen los enlaces de la bandeja del perfil `e2e`—, refresh, logout, cambio de contraseña, icono de perfil, películas similares, «me gusta», géneros favoritos y `basis`, caracteres de control, las reglas de `videoUrl`/`trailerUrl`/`subtitlesUrl` y `watched` al volver a ver) se regeneran con el procedimiento de `docs/api/README.md` (backend en el 8099 con H2 en memoria y el perfil `e2e`; nunca contra la base de desarrollo). El endpoint de la bandeja del E2E no aparece en la especificación (`@Hidden`). **Cuidado con el nombre de los métodos de los controladores:** springdoc lo usa como `operationId` y, si dos coinciden, añade `_1` a uno de ellos; al regenerar con «He olvidado mi contraseña», su `confirm` convirtió el de la verificación del correo en `confirm_1` (un cambio de contrato para cualquier cliente generado). Por eso sus métodos se llaman `requestPasswordReset` y `confirmPasswordReset`, y `AuthOpenApiDocumentationIntegrationTest` lo vigila.

**Respuestas de error en el OpenAPI.** springdoc rellena cada `@ApiResponse` sin `content` con el tipo de retorno del método. Por eso, hasta octubre de 2026, el 401 del login aparecía documentado como un `LoginResponse` (el token) y el 404 de películas como una `MovieResponse`: un cliente generado a partir del OpenAPI habría leído un error como si fuera un token. Ahora `config/ErrorResponseOpenApiCustomizer` (un `GlobalOpenApiCustomizer` registrado como `@Bean` en `OpenApiConfig`) recorre el documento ya generado y hace dos cosas:

- A toda respuesta cuyo código empieza por 4 o 5 le pone como cuerpo `application/json` con `$ref` a `ErrorResponse`.
- A los 429 les añade la cabecera `Retry-After` (entero ≥ 1).

Un tercer customizer, `config/UserWriteRateLimitOpenApiCustomizer`, añade el 429 del límite de escrituras personales a toda operación no segura de `/api/users/me` (salvo `PUT /password`; ver 11.5). Pone él mismo el cuerpo y el `Retry-After`, porque springdoc no garantiza el orden entre customizers globales.

Las 2xx conservan su tipo y los 204 siguen sin cuerpo. En los controladores basta con escribir el código y la descripción de cada error: la regla se aplica sola también a los endpoints nuevos. El esquema de `ErrorResponse` se describe con `@Schema` en el propio DTO (solo documenta, no cambia el JSON). Los seis campos fijos son `required`; `validationErrors` y `remainingAttempts` son opcionales. Si se añade un `ErrorCode` nuevo hay que explicarlo también en la descripción de `code`, o `OpenApiErrorResponseDocumentationIntegrationTest` fallará. Ese test recorre todas las rutas y falla si alguna 4xx/5xx documenta otro esquema.

Al generar `/v3/api-docs` aparece 4 veces un WARN de `SpringDocUtils` («Json Processing Exception…»). Es un fallo inofensivo de springdoc al clonar el esquema de `page`/`size` en modo OpenAPI 3.1; esos parámetros conservan sus `minimum`/`maximum`.

### 17.3 Logs

- En **`dev`**, `show-sql=true` y `format_sql=true` muestran cada consulta SQL formateada en la consola. Muy útil para ver el N+1 con tus propios ojos.
- En **`prod`**, sin SQL (puede contener datos personales) y en **formato JSON** (ECS): un objeto por línea, que herramientas como Loki, ELK o CloudWatch leen sin interpretar texto libre.
- `prod` también activa `server.shutdown=graceful`: al apagar, termina las peticiones en curso en vez de cortarlas.
- **Sin valores de filas en los errores de JDBC (todos los perfiles).** Hibernate registra cada error de JDBC en `WARN` con la categoría `org.hibernate.orm.jdbc.error`, y en una violación de unicidad ese mensaje trae el valor duplicado (PostgreSQL: `Detail: Key (email)=(ana@...) already exists.`; H2: `VALUES ( ... 'ana@...' )`). `application.properties` la pone a `OFF`; los logs JSON de `prod` usan las mismas categorías (el formato no cambia quién escribe). No se pierde información: las violaciones traducidas no son errores y `GlobalExceptionHandler` registra el `SQLSTATE`, la restricción y el origen de las demás (capítulo 16.3). En Hibernate 7 no hay otra categoría que vuelque el error (la de Hibernate 5/6, `org.hibernate.engine.jdbc.spi.SqlExceptionHelper`, ya no existe); los avisos de la base (`org.hibernate.orm.jdbc.warn`) no llevan datos de filas y siguen activos. Si una actualización de Hibernate renombra la categoría, falla `HibernateJdbcErrorLogPropertiesTest` (la compara con la constante de Hibernate y comprueba que `dev`, `prod` y `test` no la reactivan). Efecto de punta a punta: `IntegrityViolationTranslationIntegrationTest` (H2) y `PostgresIntegrityViolationLogPrivacyQaIntegrationTest`.

---

## 18. Frontend: arquitectura

### 18.1 Carpetas

```
frontend/src/
├── main.tsx            punto de entrada: monta <App/> en el HTML
├── App.tsx             proveedores globales + rutas
├── index.css           Tailwind + tokens de diseño (@theme) + utilidades propias
├── pages/              una por pantalla: HomePage, LoginPage, RegisterPage, VerifyEmailPage, MyListPage, ProfilePage, MoviesPage, SeriesPage, SeriesDetailPage
│   └── admin/          panel de administración: AdminLayout, AdminMoviesPage, MovieFormPage, AdminSeriesPage, SeriesFormPage,
│                       SeriesEpisodesSection, EpisodeFormDialog, AdminGenresPage y piezas compartidas (CoverPreview, GenreCheckboxes...)
├── components/         piezas reutilizables (Navbar, Modal, MoviePoster, Pagination, Button...) y las bases
│                       genéricas del catálogo (PosterCard, PosterRow, FeaturedBanner, MetaTags), comunes a películas y series
├── context/            estado compartido: AuthContext, ToastContext, FavoritesContext
├── hooks/              lógica reutilizable: useCatalog/usePagedCatalog, useCatalogFilters, useSeriesCatalog, useSeriesDetail, useModalDialog,
│                       useCountdown, useGenres, useDebouncedValue, useAdminSearchList, useCatalogDelete, usePageVisible...
├── lib/                sin React: api.ts, types.ts, utils.ts, catalog.ts, series.ts, catalogFilters.ts, validation.ts, movieValidation.ts,
│                       seriesValidation.ts, episodeValidation.ts, profile.ts, posterFallback.ts
└── test/               utilidades de los tests (setup, helpers, fakeTimers, pageVisibility)
```

### 18.2 Proveedores y rutas (`App.tsx`)

```tsx
<BrowserRouter>                    // enrutador (URLs sin recargar la página)
 <QueryClientProvider>             // caché de datos del servidor (TanStack Query, ver 19.3)
  <ToastProvider>                  // avisos emergentes
    <AuthProvider>                 // sesión (necesita los avisos y la caché: la vacía al cambiar de sesión)
      <SkipLink />
      <Routes>
        /login, /registro          → envueltas en RedirectIfAuthenticated
        (layout) RequireAuth + AppShell   // AppShell monta FavoritesProvider + Navbar + <main>
            /            → HomePage
            /favorites   → MyListPage
            /my-list     → redirige a /favorites
            /perfil      → ProfilePage
            /peliculas   → MoviesPage (filtros en ?genero=&anio=&orden=)
            /series      → SeriesPage
            /series/:id  → SeriesDetailPage (temporada en ?temporada=N)
            /admin       → RequireAdmin + AdminLayout (h1 «Administración» y pestañas)
                (índice)              → redirige a /admin/peliculas
                peliculas             → AdminMoviesPage
                peliculas/nueva       → MovieFormPage (alta)
                peliculas/:id/editar  → MovieFormPage (edición)
                series                → AdminSeriesPage
                series/nueva          → SeriesFormPage (alta)
                series/:id/editar     → SeriesFormPage (edición) + SeriesEpisodesSection
                generos               → AdminGenresPage
                *                     → redirige a /admin/peliculas
        *                → redirige a /
```

Un **contexto** de React es una forma de compartir un valor con todos los componentes de debajo sin pasarlo de padre a hijo. Los proveedores van en este orden porque cada uno usa al de fuera.

**Guardas de ruta** (`components/RouteGuards.tsx`):

- `RequireAuth`: sin sesión, redirige a `/login`.
- **Carga bajo demanda** (revisión M3): el panel `/admin` (`pages/admin/adminPages.ts`, un solo trozo) y las pantallas de cuenta (registro, recuperar y restablecer la contraseña, verificar el correo) se importan con `React.lazy` + `Suspense`. El panel solo se descarga **detrás de `RequireAdmin`**, así que un USER nunca baja su código; `AdminLayout` pone el `Suspense` alrededor del `Outlet` para que el título y las pestañas no desaparezcan al cambiar de sección. JavaScript inicial: de 160,7 a 146 kB con gzip; panel aparte, 15,5 kB.
- **Si falla la descarga de una pantalla diferida** (corte de red, o una pestaña abierta durante un despliegue que pide un `/assets/*-<hash viejo>.js` que ya no existe), la app ya no se queda en blanco: `lib/lazyChunks.ts` (`importChunk`) convierte el rechazo del `import()` en un `ChunkLoadError` (se decide por el tipo, no por el texto del navegador) y `components/LazyRouteBoundary.tsx` (un *error boundary*, que en React solo puede ser un componente de clase) muestra `ErrorState` con «No se pudo cargar esta pantalla» y «Recargar la página». **Hay que recargar**: `React.lazy` guarda la promesa rechazada y reintentar sin recargar no serviría. Con otro error de render dice que ha ocurrido un error inesperado, sin hablar de la conexión, y no lo oculta (React lo sigue escribiendo en la consola). Se reinicia al cambiar de ruta; en el panel queda dentro de `AppShell` (la barra sigue a la vista). No se recarga sola con `vite:preloadError`: se perdería lo escrito y podría entrar en bucle. **Foco:** al entrar navegando en una pantalla diferida, `components/LazyScreenFocus.tsx` lleva el foco al `<main>` nuevo si se había perdido (la espera y la pantalla tienen cada una su `<main>`); al entrar escribiendo la dirección no lo toca.
- **Ruta desconocida → página 404** (`pages/NotFoundPage.tsx`, dentro de `AppShell`, con `EmptyState` e «Ir al inicio»); sin sesión, lleva al login. Antes redirigía al inicio sin explicar nada.
- `RedirectIfAuthenticated`: con sesión, `/login` y `/registro` redirigen a `/`.
- `/verificar-email` no lleva ninguna guarda: el enlace del correo debe funcionar igual con o sin sesión (20.3 bis).
- Mientras comprueban la sesión («Comprobando tu sesión...») o si ese chequeo falla («No se pudo comprobar tu sesión», con «Reintentar»), estas dos guardas son la página entera: la pintan dentro de su propio `<main id="contenido">` (destino de «Saltar al contenido») y, en el error, con el título como `<h1>` **dentro** de la alerta, para que se anuncie una sola vez (`ErrorState` con `headingLevel={1}`).
- `RequireAdmin` (envuelve todo `/admin`): mientras se carga el usuario muestra «Comprobando permisos...» (así, recargar en `/admin` no expulsa a un administrador real antes de saber su rol); si la carga falla, no enseña el contenido y ofrece «Reintentar»; si el usuario es `USER`, redirige a `/`.

`RequireAuth` y `RedirectIfAuthenticated` esperan al primer chequeo de sesión (`isCheckingSession`, ver 19.2) y muestran «Comprobando tu sesión...» en lugar de redirigir o enseñar el formulario, así que no hay «parpadeo». En `RedirectIfAuthenticated` ese indicador solo tapa el formulario **la primera vez**: si con `/login` o `/registro` ya pintados otra pestaña anuncia un cambio de sesión (`session-changed`), la sesión vuelve a comprobarse, pero el formulario sigue montado y conserva lo escrito; si la comprobación encuentra una sesión, redirige a `/` como siempre. Recuerda que esto es solo experiencia de usuario: **la seguridad real la pone el backend**, que rechaza cualquier petición sin token válido.

**`FavoritesProvider` vive dentro de `AppShell`**: solo existe en la zona autenticada. Pero su lista está en la caché de TanStack Query, que sobrevive a los componentes: por eso `AuthProvider` **vacía la caché** en cada cambio de sesión (19.3) y la lista de un usuario no puede verla el siguiente.

### 18.3 El proxy de Vite

```ts
proxy: { '/api': { target: process.env.VITE_API_PROXY_TARGET ?? 'http://localhost:8080', changeOrigin: true } }
```

En desarrollo, el navegador pide `http://localhost:5173/api/movies` y Vite lo reenvía a `http://localhost:8080/api/movies`. La variable `VITE_API_PROXY_TARGET` solo la usan los tests E2E, que levantan su propio backend en el 8099.

---

## 19. Frontend: cliente de API y sesión

### 19.1 `apiFetch` (`lib/api.ts`)

**Todas** las llamadas a la API pasan por esta función. Así, el manejo de la sesión y de los errores vive en un solo sitio y las pantallas solo tienen que capturar un `ApiError` con un mensaje ya preparado.

```ts
const page = await apiFetch<PageResponse<Movie>>('/movies', {
  params: { page: 0, size: 20, sort: 'createdAt', direction: 'desc' },
  signal: controller.signal,
});
```

Qué hace, paso a paso:

1. Envía `credentials: 'same-origin'` (la cookie de sesión viaja sola) y, en todo método que no sea GET/HEAD/OPTIONS, la cabecera `X-Requested-With: StreamBox` (defensa CSRF). Ya no hay cabecera `Authorization`.
2. Construye la query con `URLSearchParams` (que codifica caracteres especiales) y omite los parámetros vacíos.
3. Convierte `body` a JSON.
4. Hace el `fetch`. Si falla la red (backend apagado, sin conexión) → `ApiError` con `status: 0` y código `NETWORK_ERROR`.
5. Lee la respuesta como texto. Si está vacía (204) devuelve `undefined`; si no es JSON válido → `INVALID_RESPONSE`.
6. **Comprueba siempre `res.ok`.** Si la respuesta es de error, construye un `ApiError`:

| Respuesta | Mensaje para el usuario | Efecto |
| :--- | :--- | :--- |
| 401 en endpoint privado | — | Primero intenta **renovar la sesión** con el *refresh token* y repetir la petición una vez (paso 8) |
| 401 en endpoint privado que no se arregla renovando | «Tu sesión ha terminado. Inicia sesión de nuevo.» (`lib/sessionMessages.ts`, `SESSION_ENDED`: neutro, porque el navegador no distingue una sesión caducada de una cerrada desde otro dispositivo con `token_version`) | Avisa a `AuthProvider` para cerrar sesión (`sessionExpired: true`) |
| 401 en endpoint público | El del servidor («Email o contraseña incorrectos») | **No** cierra sesión: aquí significa credenciales incorrectas |
| 403 | «No tienes permisos…» | **No** cierra sesión: el usuario sí está identificado |
| 429 | «Demasiados intentos. Inténtalo de nuevo en N s.» | `retryAfterSeconds` sale de la cabecera `Retry-After`; el `code` distingue `ACCOUNT_LOCKED` de `RATE_LIMIT_EXCEEDED` |
| 5xx | «El servidor ha tenido un problema…» | — |
| Otros 4xx | El `message` del servidor (ya en español y específico) | `validationErrors` se conserva para pintarlos junto a cada campo |

7. Las **cancelaciones** (`AbortController`) se relanzan tal cual. `isAbortError` las reconoce para ignorarlas: no son errores, sino peticiones que ya no interesan (el usuario salió de la pantalla o escribió otra letra en el buscador).
8. **Renovación de la sesión** (*refresh token*, capítulo 10.4 bis). El JWT de acceso dura 15 minutos; al caducar, el navegador descarta su cookie y la siguiente petición da 401. Entonces `apiFetch` hace `POST /api/auth/refresh` (sin cuerpo; el navegador pone la cookie `streambox_refresh`) y, si responde 204, **repite la petición original una sola vez**. Es seguro también en un `POST`: un 401 significa que el servidor no llegó a ejecutarla (la autenticación va antes). Según la respuesta del refresh:

| Refresh | Qué pasa |
| :--- | :--- |
| 204 | Se repite la petición y se devuelve lo que diga. Si vuelve a dar 401, sesión caducada: no hay un segundo refresh (sin bucles) |
| 401 (`SESSION_EXPIRED`, o cualquier 401) | Sesión caducada: el 401 original sigue su curso normal (aviso único, login). **Nunca** se reintenta el refresh; el servidor ya ha borrado las dos cookies |
| Red caída, 5xx, 429, 403 | **No** se cierra la sesión (no se sabe si sigue viva). Se lanza el error del refresh (`sessionExpired: false`), que la pantalla enseña con «Reintentar» |

No se intenta renovar en rutas públicas (login, registro, logout) ni en `/auth/refresh`, en peticiones canceladas, sin `AuthProvider`, ni si la petición es de una sesión ya cerrada o anterior (`canRefresh` del puente, ver 19.2): un refresh tardío podría devolver al navegador cookies válidas de la sesión que el usuario acaba de cerrar.

**Tres reglas de diseño** (todas en `lib/api.ts`, con su porqué en los comentarios):

1. ***Single-flight*.** Si varias peticiones reciben 401 a la vez (la portada lanza tres o cuatro), todas esperan la **misma** promesa de refresh (`refreshInFlight`). Cada refresh rota el token y gasta una de las 30 peticiones por minuto del límite por IP.
2. **No renovar dos veces la misma caducidad: la «generación».** `sessionGeneration` es un contador que sube con cada renovación correcta. Cada petición anota la generación con la que **sale**; si al recibir su 401 ya es otra, es que alguien renovó mientras viajaba (salió con la cookie vieja) y basta con repetirla. Es un contador y no una hora: no le afectan los cambios del reloj. Las demás pestañas se enteran por un `BroadcastChannel` (`streambox-session`), que también sube su contador.
3. **Login, logout y refresh van en fila** con el Web Lock `streambox-session` (`navigator.locks`), común a todas las pestañas del mismo origen. Así dos pestañas no renuevan a la vez y, sobre todo, un refresh no se cruza con un logout: si la respuesta del refresh llegara después de la del logout, dejaría en el navegador una cookie de acceso válida (15 min) y al recargar se «resucitaría» la sesión. Dentro del lock, antes de pedir el refresh, se vuelve a mirar la generación: si mientras se esperaba otra pestaña renovó (y lo avisó), solo se repite la petición. Las peticiones que van dentro del lock tienen un tiempo máximo de 15 s (`SESSION_REQUEST_TIMEOUT_MS`): una petición colgada no puede bloquear el login de todas las pestañas. Sin `navigator.locks` (navegadores antiguos, o http fuera de `localhost`, que no es «contexto seguro») se usa una cola local de la pestaña.

*Por qué es robusto aunque falle la coordinación.* Las cookies son comunes a todas las pestañas: un refresh de más (p. ej. si el aviso del canal llega después de soltarse el lock) envía el refresh token **actual**, no uno viejo, así que solo gasta una rotación; no cierra la sesión. El caso peligroso —reenviar un token ya rotado fuera de los 10 s de gracia, que revoca la sesión entera— solo ocurre si el navegador nunca recibe el `Set-Cookie` de una rotación (se corta la red justo después de que el servidor rote): entonces el siguiente refresh lleva el token viejo y el servidor cierra la sesión. Es el precio conocido de la rotación con detección de reutilización.

*Cancelaciones.* Si la petición se cancela antes de leer su 401, no se pide refresh. Si se cancela mientras se renueva, no se repite; pero si el refresh acaba en `SESSION_EXPIRED`, se avisa igual a `AuthProvider` (la caducidad es de la sesión, no de la petición): si no, las peticiones que siguieran llegando con 401 pedirían otro refresh condenado a la misma respuesta. Lo destapó el E2E: en desarrollo, StrictMode cancela la primera petición de cada pantalla.

Tests: `lib/api.test.ts` (*describe* «renovación de la sesión»: reintento, sin bucle, errores del refresh, concurrencia, generación, rutas públicas, cancelaciones, el canal y los Web Locks simulados con `src/test/webLocks.ts`; `src/test/setup.ts` sustituye `BroadcastChannel` por uno en memoria) y E2E en `e2e/auth.spec.ts` («Sesión renovable»).

### 19.2 `AuthContext`: la sesión

`context/AuthContext.tsx` gestiona la sesión, pero **ya no hay token en el cliente**: vive en la cookie HttpOnly `streambox_token`, invisible para JavaScript (un XSS ya no puede robarlo). La sesión se descubre al arrancar con `GET /api/users/me` (200 = sesión; 401 = `apiFetch` intenta renovarla con el *refresh token* y, si tampoco, sin sesión, en silencio; red/5xx/429 = error con «Reintentar»: «No hemos podido confirmar si tu sesión sigue abierta. Inténtalo de nuevo en unos instantes.»). Así quien vuelve al día siguiente (sin cookie de acceso, con el *refresh token* aún válido) entra sin login, todo dentro de «Comprobando tu sesión...». Hay tres estados (`unknown`, `active`, `none`) y un contador `epoch` que descarta respuestas tardías. Expone `isAuthenticated`, `isCheckingSession`, `login(email, password)` (llama a `/auth/login` y luego a `/users/me`), `logout()` (ver abajo), `isLoggingOut`, `user`, `isAdmin`, `userStatus` y `refreshUser`. Se borra al arrancar la clave `token` heredada de `localStorage`.

**Cerrar sesión lo decide el servidor (`lib/logout.ts`).** Con la sesión en una cookie HttpOnly, JavaScript no puede borrarla: solo lo hace el `Set-Cookie` de la respuesta a `POST /auth/logout`. Por eso `logout()` **no es optimista**: llama primero al servidor y solo cuando responde 2xx (o 401, «ya no había sesión») limpia la interfaz; las rutas protegidas llevan entonces al login. Si falla por red o 5xx reintenta **una vez** tras `LOGOUT_RETRY_DELAY_MS` (1 s); si vuelve a fallar —o el rechazo no es pasajero, como un 403— la sesión **sigue abierta** en pantalla y un aviso lo dice («No se ha podido cerrar la sesión: no hay conexión con el servidor. Tu sesión sigue abierta; inténtalo de nuevo.», con variante para 5xx y otra genérica; un 502/503/504 cuenta como «no hay conexión»: es lo que responde el proxy de Vite o nginx con el backend parado, y decir «el servidor ha tenido un problema» sería falso). Mientras tanto `isLoggingOut` es `true`: los botones «Cerrar sesión» de la barra y de `/perfil` dicen «Cerrando sesión...» con `aria-disabled` (no `disabled`, que sacaría el foco del menú y lo cerraría) y una copia síncrona en un `ref` impide un segundo cierre con un doble clic. *Por qué:* antes la interfaz pasaba a «sin sesión» antes de la petición y se tragaba el error; si el servidor no respondía, la cookie seguía valiendo y al recargar `GET /users/me` devolvía la sesión: en un equipo compartido, la siguiente persona entraba en la cuenta. El cierre por «sesión caducada» (401 de otra petición que el refresh no arregla) no cambia: limpia la interfaz al momento y llama al logout en modo *best-effort* para borrar las cookies. Esta petición es también la que **revoca el *refresh token*** en el servidor, y va en fila con los refresh (19.1, regla 3).

**El puente con `apiFetch`.** `api.ts` necesita saber a qué sesión pertenece cada respuesta y avisar de los 401, pero no puede importar `AuthContext` (sería una dependencia circular: el contexto ya importa `api.ts`). La solución: `api.ts` ofrece `configureAuth(puente)` y el `AuthProvider` se registra al montarse, pasando tres funciones: `getSessionKey` (devuelve el contador `epoch` de la sesión), `onUnauthorized` y `canRefresh(claveUsada)`, que solo permite renovar si hay (o puede haber, en el arranque) sesión y la petición es de la época actual. Al registrarse, `api.ts` abre además el canal entre pestañas.

**El 401 sin bucles.** Si la sesión caduca sin remedio (el refresh también da 401) y la portada lanza tres peticiones a la vez, llegan tres 401. Sin cuidado, habría tres cierres de sesión, tres avisos y tres redirecciones. El diseño lo evita:

1. `apiFetch` **no navega nunca**; tras un único refresh compartido que no renueva, solo llama a `onUnauthorized(claveUsada)`, la época de sesión con la que se hizo la petición.
2. `onUnauthorized` ignora el aviso si ya no hay sesión o si la clave usada **no es la actual** (una respuesta tardía de una sesión anterior). Un 401 durante el primer chequeo de sesión (`unknown`) deja la sesión en «sin sesión» sin toast.
3. El primer aviso cierra la sesión y muestra un único toast. Los siguientes ya encuentran la sesión cerrada y no hacen nada.
4. Al quedar `isAuthenticated = false`, `RequireAuth` redirige a `/login` **una vez**.

**Detalles que explican el código:**

- `useLayoutEffect` registra el puente **antes** que cualquier `useEffect`. Los componentes hijos lanzan peticiones en sus `useEffect` al montarse, y esos efectos se ejecutan antes que los del padre; los *layout effects* se ejecutan antes que todos ellos.
- **Los cambios de sesión se propagan a las demás pestañas.** Las cookies son comunes a todas las pestañas, pero el estado de React no: si en una pestaña se cerraba sesión y entraba otra persona, otra pestaña abierta seguía mostrando el nombre, el rol y la caché del usuario anterior mientras sus peticiones ya salían con la cookie nueva (y sus clics en favoritos cambiaban la cuenta de otro). Ahora, tras un login correcto, un logout confirmado por el servidor o una sesión caducada, la pestaña publica por el `BroadcastChannel` de `lib/api.ts` una señal `{ type: 'session-changed' }` (**sin identidad ni datos**). Las demás pasan a `applySession('unknown')`: vacían su caché, cambian de época (las respuestas viejas se ignoran) y vuelven a pedir `/users/me`. **No la reenvían**, así que no hay bucles. Avisos (`lib/sessionMessages.ts`), elegidos para ser verdad para quien mira esa pestaña: «Se ha iniciado sesión en otra pestaña como «X».» (el nombre sale de su propio `/users/me`, no del mensaje), «Se ha cerrado la sesión en otra pestaña. Inicia sesión de nuevo.», y ninguno si para esa pestaña nada ha cambiado (misma cuenta). Nunca dicen «caducada», porque sería falso. Efecto asumido: la pestaña que recibe la señal muestra un instante «Comprobando tu sesión...» y pierde un formulario sin guardar, lo que solo ocurre cuando la sesión ha cambiado de verdad (y enviarlo habría ido con la cookie de otra cuenta). Las renovaciones del *refresh token* se coordinan aparte (19.1).

**El usuario actual y su rol.** Además de descubrir la sesión, `AuthProvider` carga el usuario con `GET /api/users/me` al arrancar, tras `login()` y en cada `refreshUser()`. `useAuth()` expone `user`, `isAdmin`, `userStatus` (`idle` sin sesión, `loading`, `ready` o `error`) y `refreshUser()` para reintentar.

- **Por qué se pregunta al servidor y no se lee del JWT.** El token no lleva el rol (solo el email como `sub` y el emisor). Y aunque lo llevara, quedaría desfasado hasta que caducase (15 min, y se renueva sin cesar), mientras que el backend lee el usuario de la base de datos en cada petición y un cambio de rol es inmediato. Preguntar a `/users/me` mantiene esa misma coherencia en el cliente.
- `login(email, password)` es asíncrono: espera a `POST /auth/login` y a `GET /users/me` antes de abrir la sesión en la interfaz (así no se pinta un instante «sin rol»); si `/users/me` falla, la sesión se abre igualmente con `userStatus = 'error'`.
- **Respuestas tardías.** El resultado se guarda junto a la época de sesión (`epoch`) y al número de intento que lo pidieron, y `user`/`userStatus` se calculan comparándolo con la sesión actual: el usuario de una sesión anterior nunca se asigna a la nueva. Además, cada cambio cancela la petición en curso con `AbortController`. Son dos defensas independientes.
- **No usa TanStack Query (a propósito).** `/users/me` no es un dato más que cachear: es cómo se descubre la sesión, y su lógica de épocas y estados (`unknown`/`active`/`none`) es justo la que decide cuándo hay que vaciar la caché de los demás datos. Pasarla a `useQuery` mezclaría las dos cosas y obligaría a reescribir sus tests de casos límite (refresh, logout en vuelo, 401 tardíos) sin ganar nada. Cada cambio de sesión (`applySession`: entrar, salir, sesión caducada) llama a `queryClient.clear()`.
- **Errores.** Un 401 lo gestiona `apiFetch` como cualquier otro (cierra sesión y avisa una vez). Si falla por red o un 5xx, la sesión se mantiene con `userStatus = 'error'` e `isAdmin = false`: **falla cerrado** (ante la duda, no se muestra nada de administrador).
- **El rol del cliente solo decide qué se pinta**: la etiqueta «Administrador» del menú de usuario (`Navbar`, que muestra también «Sesión iniciada como» y el nombre), y la guarda `RequireAdmin`. La seguridad real es el 403 del backend.
- En los tests, `routeFetch` (`src/test/helpers.tsx`) responde por defecto a `/users/me` con un usuario `USER` (`makeUser`) y a `POST /api/auth/refresh` con 401 `SESSION_EXPIRED` (así un 401 simulado sigue significando «sesión caducada»), y cada test puede sobrescribirlos. `apiCalls` no cuenta ni `/users/me` ni ese refresh del arranque.

**El login** (`pages/LoginPage.tsx`) llama a `login(email, password)` del contexto (que hace `POST /auth/login` con `public: true` y luego carga `/users/me`; no hay token que guardar) y ya está: `RedirectIfAuthenticated` ve la sesión y lleva a `/`. Si la cuenta aún no ha confirmado su correo, el login responde **el mismo 401 `INVALID_CREDENTIALS`** que a una contraseña incorrecta, aunque la contraseña sea la buena (para no revelar qué correos tienen cuenta; cuenta como intento): `login()` lanza el `ApiError` antes de abrir ninguna sesión, el 401 de una petición pública no pasa por el refresh ni cierra nada (19.1) y la pantalla enseña «credenciales incorrectas» con la pista de confirmar el correo (20.5 bis). El login ya no tiene ningún 403 propio: un 403 ahí (p. ej. `CSRF_REJECTED`) es el «No tienes permisos…» genérico.

> **Hecho en la tarea 29.** El JWT va en cookie HttpOnly (`SameSite=Strict`, `Path=/api`, `Secure` según `streambox.auth.cookie.secure`/`STREAMBOX_AUTH_COOKIE_SECURE`, `true` por defecto; el compose HTTP en localhost lo pone a `false`). Después llegaron la vida corta (15 min) y el *refresh token* revocable (10.4 bis), con su renovación transparente en el cliente (19.1, paso 8), e `index.html` con `Cache-Control: no-store` (4.6). Riesgos residuales: un JWT de acceso copiado vale hasta su `exp` (≤15 min) aunque se cierre la sesión con el logout normal (con «todos los dispositivos» o al cambiar o restablecer la contraseña deja de valer al momento: `token_version`, 10.4 bis), login CSRF mitigado con SameSite, y sigue pendiente HSTS con HTTPS.


### 19.3 Caché de datos del servidor (TanStack Query)

**El problema que resuelve.** Antes cada hook de datos (`usePagedCatalog`, `useGenres`, `useSeriesDetail`, `useAdminSearchList`, `FavoritesContext`...) reimplementaba a mano la carga, el error, la cancelación de respuestas viejas (con contadores de «época» y `AbortController`) y «cargar más». Y no había caché: volver a la portada repetía todas las peticiones, los géneros los pedían cuatro pantallas por separado y, si un administrador editaba una película, los demás listados no se enteraban hasta recargar. `@tanstack/react-query` (v5, ≈10 kB gzip de lo que se usa) es la librería estándar para esto: guarda cada respuesta bajo una **clave**, la comparte entre pantallas y la invalida cuando cambia.

**Lo que no cambia: `apiFetch` sigue siendo el único cliente.** Las `queryFn` lo llaman pasando el `signal` de TanStack (`({ signal }) => apiFetch(path, { params, signal })`), así que la sesión (cookie, refresh, 401/403/429, red caída) se sigue gestionando en un solo sitio (19.1). TanStack decide **cuándo** pedir y **qué** guardar; `apiFetch`, **cómo**.

**Configuración** (`lib/queryClient.ts`, `createQueryClient`; `App` crea uno por montaje con `useState`):

| Opción | Valor | Por qué |
| :--- | :--- | :--- |
| `staleTime` | 60 s | Volver a una pantalla dentro del minuto la pinta desde la caché sin pedir nada. El catálogo cambia poco y las escrituras del panel invalidan al momento; lo que cambie OTRA persona se ve como mucho un minuto después. Con 0 (el valor por defecto) cada navegación lo pediría todo otra vez. |
| `gcTime` | 5 min | Lo que ya no usa ninguna pantalla se guarda 5 minutos («Atrás» lo enseña al instante) y luego se libera. |
| `retry` | `shouldRetryQuery` | **Un** reintento y solo en fallos pasajeros: red (status 0) o 5xx. Nunca un 4xx: un 401 ya pasó por el refresh dentro de `apiFetch` (repetirlo pediría otro refresh condenado a fallar), un 403/404 no cambia en un segundo y repetir un 429 alarga el bloqueo. El valor por defecto (3 reintentos ante todo) tardaría ~7 s en enseñar un 404. Las mutaciones no se reintentan nunca: un `POST` repetido a ciegas podría duplicar una escritura. |
| `refetchOnWindowFocus` | `true` | Al volver a la pestaña se refresca solo lo anticuado (más de un minuto). Así «Mi lista» se pone al día si se cambió en otra pestaña. |
| `networkMode` | `'always'` | Con el modo por defecto, sin conexión las consultas quedarían «en pausa» (esqueleto de carga sin fin) y los favoritos esperando sin aviso. Así `apiFetch` devuelve su error de red y la pantalla enseña «No se pudo conectar» con «Reintentar». |

`loadStatusOf(query)` traduce el estado de TanStack a los tres de las pantallas, con las reglas de siempre: `ready` si hay datos (aunque falle un refresco en segundo plano: mejor seguir enseñando lo cargado), `error` si no los hay y la carga falló, `loading` en otro caso, también mientras se **reintenta** (al pulsar «Reintentar» vuelve el esqueleto). Los textos y estados que ve el usuario no han cambiado.

**Claves** (`lib/queryKeys.ts`, todas en un sitio y tipadas). Cada una cuelga de una raíz: `movies` (portada, `/peliculas` con y sin filtros, listado del panel, presencia), `series` (listados, detalle `['series','detail',id]`, panel), `genres` y `favorites`. Un listado paginado lleva en la clave el endpoint, el tamaño, el orden y los filtros de la URL (`queryKeys.paged`), así que cada combinación de filtros es una entrada: volver a un filtro ya visto (o «Atrás») no repite la petición, y los resultados de dos filtros no se mezclan nunca. Cambiar de filtros es cambiar de clave: la lista nueva empieza en «cargando» (nunca se pinta la anterior como si fuera de los filtros nuevos) y la petición de la clave vieja se cancela al quedarse sin pantalla.

**Hooks migrados:**

- `usePagedCatalog` (y con él `useCatalog`, `useMovieResults`, `useSeriesResults`, `useLatestSeries` y `useCatalogPresence`): `useInfiniteQuery` con `getNextPageParam` según `hasNext`. «Cargar más» es `fetchNextPage` (los títulos se juntan con `mergeById`; si falla, aviso y `loadMoreFailed`); «Reintentar» es `resetQueries` (vuelve a la página 0, como antes; un `refetch` pediría una tras otra todas las páginas cargadas). La portada y `/peliculas` sin filtros comparten la misma entrada.
- `useSeriesDetail`: `useQuery`; un 404 es «no encontrada» (sin reintento), también si llega en un refresco.
- `useGenres`: la lista completa (`genres.all`) para los formularios del panel; los filtros de `/peliculas` y `/series` usan `useGenres({ withTitles })` (`GET /api/genres?withTitles=movies|series`: solo géneros con títulos visibles en ese catálogo, clave `genres.withTitles(kind)`), y la pestaña Géneros `useAdminGenres` (`GET /api/admin/genres`, clave `genres.admin`, con cuántas películas y series usan cada género). `keysAffectedBy` invalida `withTitles('movies')` y `admin` tras un cambio de películas, `withTitles('series')` y `admin` tras uno de series o episodios (el primer episodio hace visible el género de una serie), y todas las `withTitles` tras uno de géneros. El orden lo pone `select: sortGenres`. La pestaña Géneros escribe en su lista con `setQueryData` tras cada alta, renombrado o borrado confirmado; antes cancela la lectura en vuelo (si no, al llegar pisaría lo escrito con datos anteriores a la escritura) y, si aún no había lista, la vuelve a pedir, porque `setQueryData` no tendría sobre qué actuar. `useSaveFavoriteGenres` («Tus gustos») cancela igual antes de escribir.
- `useAdminSearchList`: `useQuery` con `placeholderData: keepPreviousData` (mientras llega otra página o búsqueda se ve la anterior, atenuada).
- `FavoritesContext`: ver 20.2.

**Invalidación tras escribir desde el panel** (`hooks/useInvalidateCatalog`, `keysAffectedBy`). Tras crear, editar o borrar una película se invalida `movies` + los datos personales; una serie o un episodio, `series` + los datos personales; un género, `movies` + `series` + los datos personales (los títulos llevan los nombres de sus géneros dentro). Los datos personales son `favorites` («Mi lista»), `likes` (los «Me gusta») y `recommendations` (las recomendaciones del inicio): van en todas porque guardan copias de los títulos, y las recomendaciones además cambian si cambia el catálogo. Invalidar marca la entrada como anticuada: lo que está en pantalla se pide al momento y lo demás, al volver a abrirlo (mientras llega, se ve un instante la versión anterior: es el patrón *stale-while-revalidate*). También se invalida cuando el servidor responde 404 («ya no existía»): es la prueba de que la copia local estaba desfasada.

**Primero se cancela, después se invalida.** `useInvalidateCatalog` llama a `cancelQueries` antes de `invalidateQueries`. `invalidateQueries` solo cancela una petición en curso si la entrada ya tiene datos (`data !== undefined`): en la primera carga de una clave nueva reutiliza la petición que ya iba de camino, cuya respuesta se leyó antes de la escritura, y la deja como buena. Pasaba de verdad: al borrar un título mientras llegaba su búsqueda, salía el aviso de éxito y la fila seguía en pantalla. Al cancelar antes, esa lectura se descarta y se repite. No se usa `resetQueries` porque vaciaría también lo que ya se ve y todo volvería al esqueleto de carga. Regla para cualquier escritura nueva: una lectura empezada antes de escribir no vale, así que hay que cancelarla.

**Al cambiar de sesión, la caché se vacía.** `AuthProvider` llama a `queryClient.clear()` en cada cambio (entrar, salir, sesión caducada). Sin eso, tras cerrar sesión y entrar con otra cuenta en el mismo navegador se verían los favoritos de la persona anterior (la caché sobrevive a los componentes). `clear()` además cancela las peticiones en vuelo de la sesión que se cierra.

**Lo que se dejó sin migrar, y por qué:**

- `AuthContext` (19.2): su `/users/me` es el mecanismo de sesión, no un dato.
- `SearchBar`: un *typeahead* efímero (debounce + dos búsquedas en paralelo que se pintan juntas, con fallo parcial). Nada lo comparte y la caché apenas aportaría; su único `AbortController` está en un solo efecto y probado con reloj falso.
- La carga de la película o serie a **editar** (`MovieFormPage`, `SeriesFormPage`) y el refresco de `SeriesEpisodesSection`: copian el dato una vez en el estado editable del formulario (una caché no podría actualizar lo que el administrador está escribiendo) y el diálogo de episodios **espera** a ese refresco para cerrarse con la lista nueva. Sí invalidan la caché tras guardar.
- Login, registro y logout: son acciones de un solo uso, sin datos que cachear.

**Progreso de visionado.** Las claves `progress` (película, episodio, serie y «Seguir viendo») siguen las mismas reglas: tras guardar se cancela lo que se estuviera leyendo, se escribe el progreso del título con `setQueryData` y se invalida lo demás; un cambio en el catálogo invalida todo `progress` (`keysAffectedBy`), y `queryClient.clear()` lo borra en cada cambio de sesión. Ver 15 ter.3.

**Tests.** `src/test/queryClient.tsx` crea un `QueryClient` nuevo por test (`retry: false`, `gcTime: Infinity`, sin refresco al enfocar) y `renderWithProviders` lo monta; los tests de hooks usan `queryWrapper()`. En `src/test/setup.ts`, TanStack avisa de los cambios en una microtarea en lugar de en un `setTimeout(0)`, para que `await act(...)` los incluya (y para que el reloj falso no los congele). La política de reintentos se prueba con el `QueryClient` real en `lib/queryClient.test.tsx`; la caché entre navegaciones, la invalidación tras editar y el cambio de usuario, con las rutas reales en `src/serverCache.test.tsx`; y en E2E, `admin-peliculas.spec.ts` comprueba que `/peliculas` enseña el título editado sin recargar la página.
---

## 20. Frontend: pantallas y estado

### 20.1 Portada (`pages/HomePage.tsx` + `hooks/useCatalog.ts`)

`useCatalog` carga el catálogo **de la película más reciente a la más antigua**:

- Carga inicial: `GET /movies?page=0&size=20&sort=createdAt&direction=desc`.
- «Cargar más películas»: pide la página siguiente mientras la respuesta diga `hasNext: true`, y la **añade al final** sin duplicados (`mergeById`). El banner no cambia y el scroll no salta.
- Estados separados para la carga inicial (`status`: cargando, listo, error) y para «cargar más» (`loadingMore`, `loadMoreFailed`): si falla «cargar más», no se pierde lo ya cargado; aparece un aviso y el botón pasa a «Reintentar».
- Datos en la caché de TanStack Query (19.3): la petición en vuelo se cancela al salir de la pantalla, y volver a la portada dentro del minuto no repite nada. `/peliculas` sin filtros comparte esta misma entrada.

`HomePage` reparte las películas así:

- **Banner (hero)** (`components/HeroBanner.tsx`): la primera, es decir, la más reciente. Lleva póster, título, metadatos, una sinopsis recortada a 3 líneas y sus acciones, con **una sola principal** (variante `light`) que depende de lo que tenga la película (vídeo y tráiler son opcionales, 21.4): con vídeo, «Ver ahora» (principal), «Ver tráiler» si lo hay y «Mi lista» (secundarias, `outline`) y «Más información» (terciaria, `ghost`, sin borde), que lleva a la página de la película; sin vídeo pero con tráiler, «Ver tráiler» pasa a ser la principal; sin ninguno de los dos, la principal es «Más información», que va primero, seguida de «Mi lista». Nunca hay un «Ver ahora» sin vídeo. En los metadatos, «Estreno reciente» es una etiqueta de acento (el primer `<li>` de la misma lista de datos: como `<span>` aparte, en 375 px la lista entera no cabía a su lado y la etiqueta quedaba sola en una línea), el año y la duración van en texto plano con cifras tabulares, y solo los géneros llevan etiqueta (`MovieMetaTags`): si todo es etiqueta, nada destaca. Va a sangre (todo el ancho) bajo la barra superior. Ver en 21.3 por qué el póster se muestra dos veces y por qué va junto al título.
- **Mientras carga**, la portada muestra `CatalogSkeleton`: siluetas con la forma real del banner y de una fila (`role="status"` con texto para lectores de pantalla; las siluetas están ocultas a la accesibilidad). Con un spinner, toda la pantalla cambiaba de golpe al llegar los datos; con el esqueleto, el contenido aparece donde ya se esperaba.
- **Filas** (`lib/catalog.ts` → `buildCatalogRows`, con el resto de películas): «Novedades» con las 12 primeras, y **una fila por género** que tenga al menos 3 películas (una fila con 1 o 2 queda casi vacía). Las filas de género se ordenan de más a menos películas.
- **«Películas recomendadas para ti» y «Series recomendadas para ti»** (`components/RecommendedRows.tsx` + `hooks/useRecommendations.ts`), justo después de «Novedades» y antes de la fila «Series» (sin películas en el catálogo, también antes de la fila «Series»). Piden `GET /api/users/me/recommendations?limit=12` (`RECOMMENDATIONS_LIMIT`; el servidor admite 1–24), que devuelve `{basis, movies, series}`: títulos de tus géneros favoritos («Tus gustos», 20.10 bis) y de los géneros de lo que te gusta (20.8 bis, «Me gusta»; un género favorito pesa como dos «Me gusta»), sin los que ya te gustan, cada lista ya ordenada. `basis` (`NONE | GENRES | LIKES | GENRES_AND_LIKES`, sustituye al antiguo `basedOnLikes`) dice en qué se basan, y cada fila lo cuenta en un subtítulo bajo su título (prop `description` de `PosterRow`, que es la descripción accesible de la sección), escrito por `recommendationsReason` (`lib/favoriteGenres.ts`): con `GENRES`, «Porque te gustan Acción, Drama y Comedia.» (los nombres salen de `useFavoriteGenres`, que solo se pide en ese caso; mientras llegan o si fallan, «Según los géneros que has elegido como favoritos.»); con `LIKES`, «Según los títulos que has marcado con «Me gusta».»; con los dos, «Porque te gustan …, y por los títulos que has marcado con «Me gusta».». **Dos filas y no una mezclada**: el servidor ordena cada lista por separado y no da una puntuación común, así que intercalarlas sería inventar un orden; además, cada fila de la portada es de un solo tipo de tarjeta. Cada fila sale solo si tiene títulos (`PosterRow` no pinta nada vacío). Estados: **cargando → nada por defecto** (ni hueco ni `role="status"`). Antes se pintaba siempre un `RowSkeleton` «Cargando recomendaciones...»: a quien no tiene «Me gusta» (todo usuario nuevo, casi todo ADMIN) se le anunciaba una carga que no llevaba a nada y, al desaparecer, las filas de debajo subían de golpe. Ahora el esqueleto solo sale cuando hay motivo para esperar filas (`reserveSpace` de `useRecommendations`): si la caché **ya** sabe que el usuario tiene algún «Me gusta» o algún género favorito (las entradas `['likes']`, que llena `useLikes` en la página de un título o en el perfil, y `['favoriteGenres', 'mine']`, que llenan «Tus gustos» y la respuesta del `PUT`; la portada no las pide, solo las mira con `getQueryData`) —es el caso de volver a la portada tras dar un «Me gusta», en el que la fila «Series» ya estaba a la vista y la llegada de las filas la empujaría— o si se está reintentando tras un error (`errorUpdateCount > 0`: el usuario pidió algo y debe oír que está en marcha, y el foco que deja `useRetryFocus` en el contenedor necesita que este siga visible). Para que en la primera carga las filas no empujen la portada al llegar, `HomePage` lanza la petición en su primer render (`usePrefetchRecommendations`, `usePrefetchQuery` con las mismas opciones que el hook): antes salía cuando se montaban las filas, es decir, después de que llegara el catálogo (una cascada); ahora va en paralelo con él y suele llegar a la vez. No es una petición nueva, es la misma antes. Queda un caso raro con salto hacia arriba: alguien con «Me gusta» en la caché a quien no hay nada que recomendar (esqueleto y luego nada). **Sin nada en qué basarlas (`basis: 'NONE'`: ni géneros favoritos ni «Me gusta») → la tarjeta «Dinos qué géneros te gustan y te recomendaremos títulos»** (mientras llegan las opciones de géneros, la propia tarjeta reserva su hueco, invisible con `visibility: hidden`, porque esa petición sale después de la de recomendaciones y, sin reserva, la tarjeta aparecía tarde y empujaba 160 px la fila «Series») (`components/GenresInviteCard.tsx`: «Elige entre 3 y 5 en tu perfil. También aprendemos de los títulos que marcas con «Me gusta».» y el enlace «Elegir mis géneros» a `/perfil#tus-gustos`), solo si la portada tiene películas (`inviteToChooseGenres` de `RecommendedRows`; con el catálogo vacío no habría géneros que elegir y saldría encima de «El catálogo está vacío») **y hay al menos 3 géneros elegibles** (`useGenreOptions`, `GET /api/users/me/genres/options`, que solo se pide con `NONE` y permiso para invitar): con menos, «Tus gustos» no tiene selector y la tarjeta llevaría a un callejón sin salida (revisión de `qa`). Mientras llegan las opciones, o si fallan, tampoco sale: una invitación que podría ser falsa es peor que ninguna, y «Tus gustos» sigue en el perfil. Es la vía de las cuentas que ya existían (nunca ven la pregunta de bienvenida) y de quien dijo «Ahora no». **Con base pero sin nada que recomendar → nada** (las novedades ya están encima); error → `ErrorState compact` «No se pudieron cargar tus recomendaciones» con «Reintentar», que solo repite esta petición (el resto de la portada sigue; el foco tras «Reintentar» se queda en su contenedor, enfocable por código, `RecommendationsSlot` en `HomePage`). Mismo texto para USER y ADMIN (un administrador también tiene sus «Me gusta» y sus gustos). Clave `['recommendations', { limit }]`: dato personal (la caché se vacía al cambiar de sesión: nunca se ven las del usuario anterior, lo prueba `serverCache.test.tsx`); `useLikes` la **descarta** (`resetQueries`) tras cada «Me gusta», y `useSaveFavoriteGenres` tras guardar los gustos, —así la portada no enseña ni un instante unas que «recomienden» el título al que se acaba de dar «Me gusta»— y `keysAffectedBy` la invalida tras cada cambio del catálogo. Tests: `components/RecommendedRows.test.tsx` (la tarjeta con `NONE`, el subtítulo de cada `basis` y que los géneros solo se piden si hacen falta), el bloque «Recomendadas para ti» de `pages/HomePage.test.tsx` (orden de las filas; a USER y ADMIN sin base no se les anuncia nada mientras cargan, vigilado con un `MutationObserver`, y después solo ven la tarjeta; sin películas, sin tarjeta; la petición sale en paralelo con el catálogo; hueco reservado solo si la caché sabe que hay «Me gusta» o géneros favoritos; error), `e2e/likes.spec.ts` y `e2e/favorite-genres.spec.ts`.
- **Flechas de las filas** (`components/PosterRow.tsx`, la base de `MovieRow` y `SeriesRow`, también en `/peliculas` y `/series`): «Ver anteriores/siguientes» solo se pintan **si la fila desborda** (`scrollWidth - clientWidth > 1`; el píxel de margen es por el redondeo con zoom). Motivo: en una pantalla ultraancha (~3400 px) las 12 tarjetas de «Novedades» cabían enteras y aun así se veían las flechas, que no movían nada y daban a entender que había más. Se mide en un `useLayoutEffect` (antes de pintar: no parpadean), al desplazar (`scroll`) y con un `ResizeObserver` sobre la fila **y sobre cada tarjeta** (avisa al cambiar el ancho de la ventana o el de las tarjetas, sin temporizadores); si cambian los títulos, se vuelve a medir y a observar. Con desbordamiento siguen marcándose `aria-disabled` en cada extremo, y solo se ven desde `md` (en táctil se arrastra). La cabecera de la fila reserva desde `md` el alto de las flechas (`md:min-h-10`), así que el título no salta al ocultarlas; y si la flecha que desaparece tenía el foco (p. ej. se ensancha la ventana), el foco pasa a la primera tarjeta en vez de caer al `<body>`. Tests: `components/PosterRow.test.tsx` (medidas simuladas con `src/test/fakeResizeObserver.ts`) y `e2e/catalog.spec.ts` («flechas de las filas»: 3440 px sin flechas, 1280 px con ellas en «Novedades» y sin ellas en «Series», y el paso de un ancho a otro sin mover las tarjetas).

### 20.2 «Mi lista» y favoritos (`context/FavoritesContext.tsx`)

Antes cada pantalla guardaba su propia copia de la lista y se desincronizaban. Ahora hay **una sola copia compartida**: la portada, el banner, el modal, el buscador y «Mi lista» ven siempre lo mismo.

**Actualización optimista.** Al pulsar «Mi lista», la interfaz cambia **al instante** y la petición va detrás:

1. Se marca la película como «pendiente» (el botón se bloquea; evita el doble clic).
2. Se añade o quita de la lista local inmediatamente.
3. Se envía `POST` o `DELETE` al servidor.
4. Si va bien → aviso de éxito.
5. Si falla → se **deshace solo ese cambio** (no se restaura una copia vieja de toda la lista, que podría pisar otros cambios en curso) y se avisa.
6. **Excepción**: un 409 al añadir («ya estaba») o un 404 al quitar («ya no estaba») significan que el servidor **ya tiene el estado deseado** (por ejemplo, lo cambiaste en otra pestaña). No se deshace nada; solo se informa.

**Con TanStack Query** (19.3) las dos listas van en UNA entrada de la caché (`queryKeys.favorites.all`) y añadir o quitar es una mutación (`useMutation`): `onMutate` cancela un refresco de la lista que estuviera en vuelo (traería la lista de antes del clic y pisaría el cambio) y aplica el cambio en la caché; `onError` deshace solo ese título (salvo 409/404); `onSettled` desbloquea el botón y, cuando no queda ningún cambio en vuelo, marca la lista como anticuada **sin pedirla** (pedirla tras cada clic costaría una petición por clic y reordenaría las series bajo el puntero). Si se pulsa mientras la lista aún carga, al terminar se vuelve a pedir: esa carga pudo salir antes del cambio.

Tres detalles añadidos tras la revisión de `qa`:

- **Se reafirma lo confirmado.** `onMutate` solo cancela los refrescos que ya estaban en vuelo; uno que empezara mientras viajaba la petición (volver a la pestaña, reconectar, una invalidación del panel) traía la lista sin el cambio y lo pisaba: el aviso decía «se ha añadido» y el corazón salía vacío. Ahora `onSuccess` (y la rama 409/404 de `onError`) vuelven a aplicar el estado que confirmó el servidor, sin duplicados y sin pedir la lista otra vez (`applyConfirmed`).
- **Un aviso por racha de fallos.** Con el servidor caído, cada vuelta a la pestaña volvía a pedir la lista y lanzaba otro «No se pudo cargar tu lista». Ahora se avisa una vez hasta la siguiente carga correcta.
- **Nada de avisos de una sesión ya cerrada.** `onMutate` guarda la época de la sesión; si cuando responde el servidor la sesión ya es otra (se cerró sesión con la petición en vuelo), no se avisa ni se toca la caché, que ya es de otra persona.

**Vaciar la lista no es optimista**: es destructivo, así que primero se confirma con un diálogo y se espera a la respuesta del servidor.

**La lista vacía enseña qué va a pasar.** En lugar de un icono genérico, `EmptyState` recibe en la prop `visual` una ilustración decorativa (tres huecos de póster en abanico con un «+») y el texto nombra el botón que hay que pulsar. Un estado vacío es la primera vez que el usuario ve esa pantalla: debe decirle cómo llenarla.

### 20.3 Registro (`pages/RegisterPage.tsx` + `lib/validation.ts`)

- Valida en el navegador con **los mismos límites que el backend** (usuario 3–50, contraseña 12–64, email), para dar feedback inmediato. **La validación que manda es la del servidor**: la del cliente se puede saltar. El resto de la política de contraseñas (comunes, datos personales, 72 bytes; capítulo 10.5) solo la comprueba el servidor, y su mensaje se pinta junto al campo: así la lista de contraseñas comunes no se duplica en el cliente.
- Si el servidor devuelve `validationErrors`, cada mensaje se pinta junto a su campo y el foco va al primer error.
- 409 `USER_ALREADY_EXISTS` ya solo significa **nombre de usuario en uso**: el mensaje va junto al campo «Nombre de usuario» (con el foco en él). Un email repetido no da error: el servidor responde 202 igual que con uno nuevo, para que el registro no revele quién tiene cuenta. Si el nombre es el mismo de un registro que esta pantalla ya envió con éxito (se pulsó «Corregir el correo» y se reenvió con otro correo), se añade la pista «Si es el que usaste hace un momento, lo tiene reservado aquel registro hasta que caduque su enlace (24 h): elige otro.»: la cuenta pendiente reserva su nombre hasta que su enlace caduca (liberarlo antes dejaría a cualquiera borrar el registro pendiente de otra persona) y, sin la pista, «ya está en uso» parecería absurdo justo después de elegirlo. Con otro nombre la pista no sale (no sería verdad).
- 429: el botón se bloquea con una cuenta atrás (`hooks/useCountdown.ts`) usando `retryAfterSeconds`. La cuenta atrás es solo comodidad: el límite real lo impone el servidor.
- **Éxito (202): pantalla «Revisa tu correo»** (`CheckYourEmail`, dentro de `RegisterPage`, sin cambiar de ruta; el foco va a su título). **A la vista solo quedan dos frases** (que llegará un enlace que caduca en 24 horas y qué hacer si no llega); los casos raros —«si ya tenías una cuenta con ese correo…» y la excepción de la contraseña— van plegados en un `<details>` titulado «¿Ya tenías una cuenta con este correo?» (revisión D-3: eran cuatro párrafos para todo el que se registra). El título es una pregunta: sigue sin afirmar ni negar que la cuenta exista. Los textos completos: No inicia sesión ni navega: la cuenta queda pendiente hasta que se pulsa el enlace del correo (20.3 bis). Como la respuesta es la misma exista o no el email, **ningún texto afirma que la cuenta se haya creado** ni que «te hemos enviado» nada: «Si la dirección X es correcta, en unos minutos te llegará un correo con un enlace para confirmar tu cuenta. El enlace caduca en 24 horas», más «Si ya tenías una cuenta con ese correo, te lo recordaremos en ese mensaje» (el backend manda entonces un aviso en lugar del enlace), «Si este correo ya tenía una cuenta, la contraseña que vale es la de esa cuenta, no la que acabas de escribir. Solo hay una excepción: si ya te habías registrado, nunca confirmaste el correo y el enlace que te enviamos al registrarte (y cualquier otro que pidieras) ya ha caducado, aquel registro se sustituye por este y vale la contraseña nueva» (el backend **no toca la cuenta existente y conserva su contraseña**: si la cambiara, cualquiera podría cambiar la de una cuenta ajena conociendo su correo. Solo sustituye un registro pendiente cuyo primer enlace se envió al darse de alta y cuyos enlaces han caducado todos; la frase lo describe como «el enlace que te enviamos al registrarte» porque las cuentas heredadas de antes de la `V9`, pendientes y sin ningún enlace de alta, nunca se sustituyen: un texto con «si aquel enlace aún no ha caducado» les mentía) y la pista del spam. Salidas: «Reenviar el correo» (`components/ResendVerification.tsx`; **empieza un minuto en espera**, porque acaba de salir un correo y cada reenvío invalida el anterior), «Corregir el correo» (vuelve al formulario con lo escrito y el foco en el email) y «Inicia sesión» en el pie. El texto del 202 del servidor no se enseña: la pantalla pone el suyo.
- **Aspecto** (común a login, registro y `/verificar-email`, `components/AuthLayout.tsx`): formulario sin tarjeta, en una columna `max-w-sm`, con una luz radial ámbar muy tenue desde arriba (solo CSS, retoma el punto del logo). La tarjeta centrada era el patrón de plantilla más reconocible y, en móvil, estrechaba los campos. Los campos (`FormField`) usan el token `field-border` (ver 21.1). `AuthLayout` acepta `titleRef`: el `<h1>` pasa a ser enfocable por código para las pantallas que cambian de estado sin cambiar de ruta.

### 20.3 bis Confirmación del correo (`pages/VerifyEmailPage.tsx`, `lib/emailVerification.ts`)

**Por qué existe.** Antes cualquiera podía registrarse con el email de otra persona y el registro decía si un email ya tenía cuenta. Ahora la cuenta nace pendiente, no puede iniciar sesión hasta confirmar el correo, y el registro y el reenvío contestan siempre lo mismo (backend: capítulo 10.5).

**El enlace** del correo es `<origen>/verificar-email#token=…`. El token va en el **fragmento** (tras `#`), que el navegador nunca envía al servidor: no queda en los logs de nginx ni en el `Referer`.

**La página** (`/verificar-email`, ruta pública **sin guarda** en `App.tsx`: funciona igual con o sin sesión, y no redirige a nadie):

1. Lee el token del fragmento (`readVerificationToken`, que es `readLinkToken` de `lib/linkToken.ts`, común con `/restablecer-contrasena`: solo caracteres Base64URL y como mucho 512; cualquier otra cosa se trata como «sin token» sin preguntar al servidor) y lo **quita de la barra de direcciones** con `navigate(..., { replace: true })` (un `history.replaceState` que React Router conoce): no queda en el historial. Desde ahí solo vive en el estado del componente.
   - **Otro enlace en la misma pestaña.** Pegar un `…/verificar-email#token=…` nuevo con la página abierta (lo normal tras pedir uno desde «enlace no válido») no recarga: solo cambia el fragmento, el navegador lanza un `popstate` y React Router actualiza `location`. Por eso la página no lee el token solo al montar: compara `location.hash` en cada render con el último visto (`hooks/useHashLinkToken.ts`, común con `/restablecer-contrasena`) y, si es uno nuevo no vacío, vuelve a montar el flujo (`VerificationFlow`, con otra `key`) en «Confirma tu correo» con el token nuevo, sin el error, la cuenta atrás ni la respuesta tardía del enlace anterior, y con el foco en el título. Quitar el fragmento de la URL también cambia `hash` (a vacío): eso no es un enlace nuevo y el token leído se conserva (si no, la limpieza mandaría a «no válido»). Antes, el usuario se quedaba atascado en «no válido» hasta recargar (lo destapó el E2E de `email-verification.spec.ts`).
2. **No confirma al cargar.** Pinta «Confirma tu correo» y un botón «Confirmar mi correo». Los antivirus y filtros del correo abren los enlaces para revisarlos; si la página confirmara sola, ese robot gastaría el token (de un solo uso) y la persona vería «enlace no válido» sin haber hecho nada. La página lo explica en una línea.
3. Al pulsar, `POST /api/auth/email-verification` con `{ token }` (`public: true`):
   - **204** → «Correo confirmado. Tu cuenta ya está activa.» con el botón «Iniciar sesión» (o «Ir al inicio» si ya hay sesión en el navegador).
   - **400 `INVALID_VERIFICATION_TOKEN`** (inválido, caducado o ya usado: el servidor no distingue, a propósito) o `VALIDATION_ERROR` → «El enlace no es válido o ha caducado. Cada enlace sirve una sola vez y caduca a las 24 horas.» Explica que quien ya confirmó solo tiene que iniciar sesión y ofrece un formulario para pedir un enlace nuevo (hay que escribir el email: el enlace no lo trae). Es también el estado de un enlace sin token.
   - **429**, red caída, 5xx → aviso (`FormAlert`) y el mismo botón para reintentar (con cuenta atrás si hay `Retry-After`). El token sigue en memoria.
4. Al pasar a «confirmado» o «no válido», el foco va al título (`titleRef`), que es lo que cambia.

**Reenviar el correo** (`hooks/useResendVerification.ts` + `components/ResendVerification.tsx`), compartido por «Revisa tu correo», la pista del login (20.5 bis, con su propio botón «Reenviar el correo de confirmación») y el formulario de enlace no válido (`components/RequestLinkForm.tsx`, el mismo que usa `/restablecer-contrasena`). `useResendVerification` es `hooks/useEmailLinkRequest.ts` (la lógica común de «pedir un correo con enlace»: aviso, espera de un minuto y 429) con la llamada y el aviso de la confirmación: `POST /api/auth/email-verification/resend` con `{ email }`. Tras un 202, «Si hay una cuenta pendiente de confirmar con X, te llegará un enlace nuevo en unos minutos, salvo que ya hayas pedido varios hace poco. Usa siempre el del correo más reciente.» (no promete el correo ni da por muertos los enlaces anteriores: el límite silencioso del servidor por cuenta —3 correos por hora contando el del registro, 1 por minuto— responde el mismo 202 sin enviar nada y entonces el último enlace recibido sigue valiendo; recargar la página reinicia la espera del cliente y es fácil toparse con él; en `role="status"`, una región que existe siempre para que el lector la anuncie) y un minuto de espera (`RESEND_COOLDOWN_SECONDS`) con el botón en «Reenviar en 45 s». Un 429 dice «Has pedido demasiados correos seguidos. Podrás pedir otro en N» (`role="alert"`) y bloquea el botón con la espera de `Retry-After`. `useCountdown` admite una cuenta atrás inicial (su segundo parámetro) para que el botón salga en espera desde el primer pintado, sin un instante activo.

Tests: `pages/VerifyEmailPage.test.tsx`, `lib/emailVerification.test.ts` y los de registro y login.

### 20.3 ter Recuperar la contraseña (`pages/ForgotPasswordPage.tsx`, `pages/ResetPasswordPage.tsx`, `lib/passwordReset.ts`)

**Por qué existe.** Sin esto, quien olvidaba su contraseña perdía la cuenta, y quien registraba primero el correo de otra persona con su propia contraseña podía retenerlo para siempre (una cuenta pendiente no se sustituye mientras su enlace esté vigente, y las heredadas nunca). Ahora quien controla el buzón elige una contraseña nueva con un enlace del correo y, al hacerlo, **la cuenta queda con el correo confirmado** (acaba de demostrar que el buzón es suyo). Backend: capítulo 10.6 (reglas de seguridad en 10.5 y 11).

**Las tres piezas:**

1. **Login** (`pages/LoginPage.tsx`). Bajo el formulario, después del botón (así el Tab va de la contraseña a «Iniciar sesión»), el enlace «¿Has olvidado tu contraseña?». La pista del 401 (20.5 bis) añade, fuera de su región `role="status"`, «¿No recuerdas la contraseña? Restablécela: al hacerlo, tu correo también queda confirmado.», verdad en los tres casos (contraseña equivocada, cuenta pendiente o heredada, correo sin cuenta). Los dos enlaces pasan el correo escrito (en la pista, el del intento) si tiene buen formato, **en el `state` de la navegación y nunca en la URL** (`forgotPasswordState`; un correo en la barra acabaría en el historial, los logs y el `Referer`). La página de destino lo comprueba (`emailFromLocationState`) en lugar de fiarse.
2. **`/recuperar-contrasena`** («¿Has olvidado tu contraseña?»; pública y **sin guarda**, como `/verificar-email`: quien tiene la sesión abierta y no recuerda la contraseña también puede usarla). Campo de correo validado en el cliente → `POST /api/auth/password-reset` `{ email }` (`public: true`):
   - **202** → «Revisa tu correo» (foco al título), que **no afirma que la cuenta exista**: «Si hay una cuenta con X, en unos minutos te llegará un correo con un enlace para elegir una contraseña nueva. El enlace caduca en 1 hora y solo sirve una vez. Si ya habías pedido varios hace poco, puede que no llegue otro: usa el del correo más reciente.» (el límite por cuenta del servidor, 3 por hora y 1 por minuto, es **silencioso**: el mismo 202 sin enviar nada), «Si aún no habías confirmado tu correo, al elegir la contraseña nueva quedará confirmado y podrás entrar.» y la pista del spam, que deja ver sin afirmarlo que un correo sin cuenta no recibe nada (con «puedes crear una cuenta» si no hay sesión). Salidas: «Reenviar el enlace» (en espera el primer minuto; aviso `RESET_REQUEST_DONE_MESSAGE`: «Si hay una cuenta con X, te llegará un enlace nuevo en unos minutos, salvo que ya hayas pedido varios hace poco. Usa siempre el del correo más reciente.»), «Corregir el correo» (vuelve con lo escrito y el foco en el campo) e «Inicia sesión» (o «Ir al inicio» con sesión). El texto del 202 del servidor no se enseña.
   - **400 `VALIDATION_ERROR`** → el motivo junto al campo. **429** → «Has pedido demasiados correos seguidos. Podrás pedir otro en N» y el botón en «Reintentar en N». Red o 5xx → aviso y reintentar.
3. **`/restablecer-contrasena`** (`#token=…`; pública y sin guarda). Lee el token y lo quita de la URL con `hooks/useHashLinkToken.ts`, el mismo de `/verificar-email`, que también trata un `#token` nuevo con la página abierta como un enlace nuevo (`ResetFlow` se vuelve a montar con otra `key`, sin errores, cuentas atrás ni respuestas tardías del anterior, y con el foco en el título). Sin token o con formato imposible → directamente «enlace no válido», sin preguntar. Con token: «Elige una contraseña nueva», con «Contraseña nueva» y «Repite la contraseña nueva» (`autoComplete="new-password"`; sin el campo oculto de usuario del perfil, porque la página no sabe de qué cuenta es el enlace), validados con `validatePasswordReset` (`lib/validation.ts`: 12–64 caracteres y que coincidan). Abrir el enlace no gasta nada (hay que escribir la contraseña), así que los antivirus del correo no pueden estropearlo. `POST /api/auth/password-reset/confirm` `{ token, newPassword }`:
   - **204** → «Contraseña cambiada. Ya puedes iniciar sesión con tu contraseña nueva.», «Por seguridad, se han cerrado todas las sesiones abiertas con tu cuenta.» (también los JWT de acceso, al momento: `token_version`) y el botón «Iniciar sesión». **No inicia sesión.**
   - **400 `INVALID_RESET_TOKEN`** (inválido, caducado, usado o sustituido: el mismo cuerpo) o `VALIDATION_ERROR` del campo `token` → «El enlace no es válido o ha caducado. Cada enlace sirve una sola vez y caduca en 1 hora.», con «si ya cambiaste la contraseña con este enlace, entra con la nueva; si pediste varios, solo vale el del correo más reciente» y el formulario para pedir otro (`components/RequestLinkForm.tsx`, común con `/verificar-email`). El texto no promete el envío («si hay una cuenta con él, te llegará un enlace nuevo»; en `/verificar-email`, «si hay una cuenta pendiente de confirmar con él»): el 202 es siempre igual y no se manda nada sin cuenta (o ya confirmada) ni tras el límite silencioso por cuenta, justo el caso de quien pidió varios. Lo vigila `pages/LinkInvalidCopy.qa.test.tsx`.
   - **400 `VALIDATION_ERROR` de `newPassword`** (contraseña común, con el usuario o el correo de la cuenta: reglas que solo conoce el servidor) → el motivo junto al campo, con el foco en él. **El token no se gasta**: sigue en memoria y se reintenta.
   - **429**, red, 5xx → aviso (con cuenta atrás si hay `Retry-After`) y el mismo botón; lo escrito se conserva.

**La sesión de este navegador.** El servidor revoca todas las sesiones de la cuenta. Si al cambiar la contraseña había una sesión abierta aquí, la página la cierra con el `logout` normal de `AuthContext` (borra las cookies en el servidor, vacía la caché y avisa a las demás pestañas), **en silencio**. Sin eso, si era de la misma cuenta, seguiría en pantalla hasta su siguiente petición (su JWT de acceso ya no vale: 401) y entonces saltaría «Tu sesión ha terminado», un aviso confuso justo después de restablecerla; si era de otra cuenta, cerrarla también es lo esperable (quien acaba de cambiar la contraseña va a entrar con la suya). Se lanza desde el envío del formulario y no desde un efecto, para no cerrar nunca una sesión que se abra después en otra pestaña; si el arranque aún comprobaba la sesión, se cierra por si acaso, sin decir «se ha cerrado». Mientras se cierra: «Cerrando la sesión abierta en este navegador...» y el botón desactivado «Cerrando la sesión...» («Iniciar sesión» llevaría al inicio mientras haya sesión); después, «También se ha cerrado la sesión que había abierta en este navegador.». Si el servidor no lo confirma (red, 5xx...), además del aviso de `AuthContext`, «No se ha podido cerrar la sesión abierta en este navegador. Ciérrala antes de entrar con tu contraseña nueva.» con el botón «Cerrar sesión» para reintentar. No cambia nada del cliente de la API ni de `AuthContext` (cap. 19).

**Para cualquier cuenta** (verificada, pendiente, heredada o ADMIN) los textos son los mismos y verdaderos (cap. 20.9): ninguno afirma que la cuenta exista y todos tienen salida (reenviar, corregir, pedir otro enlace, iniciar sesión o registrarse).

**Piezas comunes con la confirmación del correo** (20.3 bis): `lib/linkToken.ts` (`readLinkToken`), `hooks/useHashLinkToken.ts` (leer, limpiar y vigilar el `#token`), `hooks/useEmailLinkRequest.ts` (pedir un correo con enlace: aviso, espera de un minuto, 429) y `components/RequestLinkForm.tsx` (el formulario «pedir un enlace nuevo»).

Tests: `pages/ForgotPasswordPage.test.tsx`, `pages/ResetPasswordPage.test.tsx`, `lib/passwordReset.test.ts`, los nuevos del login (`pages/LoginPage.test.tsx`) y, de punta a punta, `e2e/password-reset.spec.ts` (flujo completo desde el login, enlace usado y sustituido, contraseña rechazada sin gastar el enlace, cuenta pendiente que queda confirmada, sesiones anteriores cerradas y misma respuesta con y sin cuenta). Las dos páginas están en `PUBLIC_PAGES` de `e2e/accessibility.spec.ts`.

### 20.4 Avisos (`context/ToastContext.tsx`)

`useToast()` ofrece `success`, `error`, `info` y `errorFrom(error, mensajePorDefecto)`. Máximo 4 a la vez; desaparecen solos (5 s, o 9 s los errores, que necesitan más tiempo de lectura) y se pausan al pasar el ratón o el foco por encima (al salir, la cuenta vuelve a empezar entera). `errorFrom` ignora los errores de sesión caducada, que ya tienen su propio aviso.

**Avisos en una pestaña oculta.** Con dos pestañas abiertas, cerrar la sesión en una hace que la otra, en segundo plano, avise «Se ha cerrado la sesión en otra pestaña…» (señal `session-changed`, cap. 19). Antes ese aviso caducaba a los 5 s aunque nadie mirase esa pestaña, y al volver ya no estaba. Ahora se tiene en cuenta `document.visibilityState` (hook `hooks/usePageVisible`, con `useSyncExternalStore` y el evento `visibilitychange`):

- **Si el aviso nace con la pestaña oculta**, `ToastProvider` lo guarda pero no lo pinta (`revealed: false`) hasta que la pestaña vuelve a verse. Como la cuenta atrás vive en `Toast` y empieza al montarse, dura sus segundos completos a partir de ese momento. Además, así un lector de pantalla lo anuncia al volver: las regiones `aria-live` solo anuncian *cambios*, y un cambio en una pestaña de fondo no se anuncia (si se hubiera insertado entonces, al volver estaría ahí, en silencio).
- **Si la pestaña se oculta con el aviso ya en pantalla**, `Toast` pausa la cuenta atrás y, al volver, sigue con el tiempo que le **quedaba** (lo mide con `Date.now()` al pausar y lo guarda en un `ref`). El aviso no se desmonta, así que no se anuncia dos veces; por lo mismo, los avisos ya pintados se marcan `revealed: true` y no se esconden si la pestaña se vuelve a ocultar.

Solo `'hidden'` cuenta como oculta (el antiguo `'prerender'` cuenta como visible, para no dejar nada esperando para siempre). Tests: `context/ToastContext.test.tsx` (reloj falso con `Date`, `installManualTimers({ withDate: true })`, y visibilidad simulada con `test/pageVisibility.ts`) y, de punta a punta, el de la pestaña oculta en `context/AuthContext.test.tsx`.

### 20.5 Buscador (`components/SearchBar.tsx`)

> **Límite y limpieza del texto** (`lib/titleSearch.ts`): el campo admite como mucho `TITLE_SEARCH_MAX_LENGTH = 150` caracteres (lo mismo que valida el backend) y, antes de enviar, cada tabulador o salto de línea pegado se convierte en un solo espacio (borrarlo pegaría las palabras: «Blade	Runner» → «BladeRunner»). Si aun así llega el 400 `VALIDATION_ERROR` de `title`, se muestra el motivo del servidor junto al campo (`aria-invalid`), nunca el error genérico, y no se cierra la sesión. El panel hace lo mismo y, en ese caso, ofrece «Borrar búsqueda» en vez de «Reintentar» (la misma petición fallaría igual).

- **Debounce de 300 ms**: no busca con cada tecla, sino cuando dejas de escribir 300 ms.
- **Cancelación**: si escribes otra letra mientras una búsqueda está en vuelo, la anterior se cancela. Sin esto, una respuesta lenta antigua podría llegar después y sustituir a la nueva.
- Pide a la vez `/movies/search?title=...&size=10&sort=title` y `/series/search?...` (mismo texto) y pinta dos grupos, «Películas» y «Series».
- **Títulos parecidos (`approximate`).** Si ningún título *contiene* el texto, el servidor puede devolver los de título parecido (tolerancia a erratas, solo en PostgreSQL; `approximate: true` en la página, ordenados por parecido). Cada tipo decide por su cuenta, así que el texto depende de la combinación (`summarizeApproximate`): si los dos son aproximados, o uno lo es y el otro no trae nada, encima de la lista sale «No hay títulos que contengan «interstelar». Quizá buscabas:»; si el otro grupo sí trae coincidencias, solo «Ninguna película contiene «interstelar»: las películas de la lista tienen un título parecido.» (o «serie»), porque decir «no hay títulos» sería mentira; si el otro falló, «Ninguna película contiene «…». Quizá buscabas:» (de ese no se sabe nada). El grupo aproximado se llama «Películas con título parecido» / «Series con título parecido», el aviso describe el `listbox` (`aria-describedby`) y la región `aria-live` lo anuncia («No hay títulos que contengan interstelar. 1 título parecido: 1 película. …»). Un «aproximado» sin títulos es «Sin resultados».
- Teclado: ↑/↓ recorren los resultados, Intro abre la película. **Escape va por pasos** (patrón *combobox* de la APG): el primero cierra la lista y conserva lo escrito (↓ la vuelve a abrir), el segundo vacía el campo; en móvil, el tercero pliega el buscador y devuelve el foco a la lupa. Un Escape sin nada que cerrar no se consume.
- **En móvil (< 768 px) el buscador va detrás de una lupa** (`aria-expanded`/`aria-controls`, 44×44): al pulsarla se despliega y el foco va al campo en el mismo clic (`flushSync`, porque Safari de iOS solo saca el teclado si el foco llega dentro del gesto del usuario). Se pliega solo al cambiar de página. Es el mismo `SearchBar` en todos los anchos (sin duplicar ARIA ni ids).
- La opción resaltada lleva un contorno de acento alrededor de toda la fila (3,5:1 sobre el fondo), no una barra lateral de color: esa barra es uno de los patrones que más delatan una interfaz generada y, además, solo marca un borde.

### 20.5 bis Login: intentos restantes y bloqueo (`pages/LoginPage.tsx`)

`ApiError` expone `remainingAttempts` (tipado y opcional), copiado del cuerpo del error. La pantalla decide por `status`, `code` y ese campo, nunca por el texto:

- **401 con `remainingAttempts`**: el error genérico («Correo o contraseña incorrectos.») y, debajo, «Te quedan N intentos antes de que la cuenta se bloquee 15 minutos.» (en singular con 1, y más visible). Todo 401 lleva además la pista de correo sin confirmar (ver abajo).
- **429 `ACCOUNT_LOCKED`**: «Tu cuenta está bloqueada temporalmente por demasiados intentos fallidos» con una cuenta atrás legible en minutos y segundos, y el botón bloqueado (`useCountdown` + `retryAfterSeconds`).
- **429 `RATE_LIMIT_EXCEEDED`** (límite por IP): el aviso de «demasiados intentos», distinto del anterior, y sin pista (no dice nada de la cuenta).
- **403** (cualquier código, p. ej. `CSRF_REJECTED`): «No tienes permisos para realizar esta acción.». El login ya no tiene un 403 propio (antes era `EMAIL_NOT_VERIFIED`, ver abajo).
- **Red caída, 5xx, 400**: el mensaje de `apiFetch`, sin pista.

**Pista de correo sin confirmar** (`UnconfirmedEmailHint`). *El problema:* antes, una cuenta pendiente con la contraseña correcta recibía un 403 `EMAIL_NOT_VERIFIED` y una incorrecta, un 401. Quien conociera la contraseña de un registro reciente (la que él mismo escribió al registrarse con el correo de otra persona) podía distinguir «este correo tiene cuenta pendiente» de «no tiene cuenta» (hallazgo QA-1). *La solución (decisión del autor):* el backend responde a una cuenta pendiente **exactamente lo mismo** que a una contraseña incorrecta (401 `INVALID_CREDENTIALS`, con `remainingAttempts`, y cuenta como intento: al 5.º, 429 `ACCOUNT_LOCKED`). *La contrapartida:* quien se acaba de registrar e intenta entrar ve «credenciales incorrectas». Como la interfaz tampoco puede distinguir los casos, en **todo** 401 y en el 429 `ACCOUNT_LOCKED` (una cuenta pendiente que reintenta con la contraseña buena acaba bloqueada) sale, debajo del error, una pista escrita para ser verdad en los tres casos (contraseña incorrecta de una cuenta confirmada, cuenta pendiente y correo sin cuenta):

> **¿Te acabas de registrar o aún no has confirmado tu correo?**
> Hasta que lo confirmes no podrás entrar, aunque la contraseña sea correcta. Pulsa el enlace del correo de confirmación de StreamBox (mira también en spam); si no tienes ninguno o ha caducado, pide uno nuevo para X.
> [Reenviar el correo de confirmación]

- Va **debajo del formulario** (tras «¿Has olvidado tu contraseña?»): encima, sus ~300 px dejaban el botón «Iniciar sesión» fuera de la pantalla de un móvil tras cada error (revisión D-2).
- Es una pregunta y no afirma que la cuenta exista ni que se haya enviado nada; el aviso del reenvío tampoco (el 202 es igual siempre, 20.3 bis). «Si no tienes ninguno» cubre las cuentas heredadas de antes de la `V9`, pendientes y sin ningún correo recibido.
- **Tono de pista, no de error:** superficie y borde neutros (`bg-surface`, `border-line`; ni el rojo del aviso ni el ámbar del acento), **debajo** del aviso rojo: el orden de lectura es error (con los intentos que quedan) → pista → botón y no tapa `remainingAttempts`.
- **X es el correo del intento** (recortado), no lo que haya después en el campo: el texto dice a quién se enviará. Con un correo mal formado (`emailError`) no sale la pista: no puede haber ninguna cuenta a la que enviar nada.
- **Accesibilidad:** el texto va en una región `role="status"` (cortés: el lector lee primero la alerta del error y después la pista, sin interrumpirla) que, como su contenedor, existe siempre aunque esté vacía; el botón queda fuera de la región.
- **El componente no se desmonta entre intentos:** el estado del reenvío (`useResendVerification`: la espera de un minuto y su aviso) vive en él, así que volver a intentar entrar no reactiva el botón al momento (otro reenvío invalidaría el enlace que acaba de salir). Por eso la pista usa el hook y `ResendNotice` con su propio botón, y no `ResendVerificationButton`. La pista se retira con el aviso al que acompaña (al reenviar el formulario o al acabar la espera del bloqueo).

Debajo del botón de la pista, fuera de su región viva, «¿No recuerdas la contraseña? Restablécela: al hacerlo, tu correo también queda confirmado.» (a `/recuperar-contrasena` con el correo del intento; 20.3 ter). Bajo el formulario está siempre «¿Has olvidado tu contraseña?».

Al terminar la espera, el aviso desaparece y el botón se reactiva. Los avisos de error van en `role="alert"`; la pista, en `role="status"`.

### 20.6 Modales (`components/Modal.tsx` + `hooks/useModalDialog.ts`)

Usan el elemento nativo `<dialog>` con `showModal()`, que ya da: capa por encima de todo, fondo inerte y foco atrapado dentro. El hook añade lo que el navegador no hace:

- Recuerda qué elemento lo abrió y **le devuelve el foco** al cerrar.
- **Bloquea el scroll** de la página de fondo (con un contador, por si hubiera modales anidados).
- Pone el foco inicial donde toca («Cerrar el tráiler» en el del tráiler; «Cancelar» en la confirmación, que es la opción segura).
- Escape y clic en el fondo cierran.

Un detalle: un `<dialog>` modal vuelve inerte todo lo de fuera, incluidos los avisos. Por eso, mientras hay un modal abierto, `ToastContext` mueve los avisos **dentro** del diálogo (con un *portal*, `registerHost`). **Solo los avisos nacidos con el modal abierto**: los anteriores se quedan en la página, detrás del fondo. Antes se trasladaban todos, y el aviso de la acción anterior («Episodio añadido») se colaba en el siguiente diálogo y le tapaba los botones durante 5 s. Era un fallo real que destapó el E2E de episodios; lo cubre un test de `ConfirmDialog.test.tsx`.

**Entrada con movimiento.** El `<dialog>` aparece con un fundido y una escala de 96 % a 100 % en 200 ms. Los avisos suben 8 px en 250 ms. Las dos animaciones son **transiciones** y no `@keyframes`: una transición se puede interrumpir a mitad (si cierras el modal mientras entra, vuelve desde donde está, sin saltos). El estado inicial se define con `@starting-style` (en `index.css` para el diálogo y con la variante `starting:` de Tailwind en `Toast.tsx`). La curva es `ease-out-strong` (`cubic-bezier(0.23, 1, 0.32, 1)`, token en `@theme`): arranca rápido y frena suave, de modo que la respuesta se percibe inmediata. Con `prefers-reduced-motion` se **conservan los fundidos de opacidad** (no marean y avisan de que algo apareció) y se quita el movimiento: el diálogo no crece (`@starting-style` con `scale: 1` dentro del `@media` de `index.css`), el aviso no sube (`motion-reduce:starting:translate-y-0`), y los hundidos al pulsar, el zoom de `PosterCard` y los giros/pulsos se anulan con la variante `motion-reduce:`. La regla global solo deja a ~0 ms las animaciones sueltas (`@keyframes`) y el scroll suave. `src/index.css.test.ts` comprueba que esa regla no vuelva a anular las transiciones.

### 20.7 Panel de administración (`pages/admin/`)

Solo para `ADMIN`. La barra muestra el enlace **«Administrar»** únicamente si `isAdmin` (y no mientras se carga el usuario). En 375 px se reduce al icono, con su nombre accesible. Todo `/admin` va dentro de `RequireAdmin`, pero recuerda que **esto es solo interfaz**: quien protege los datos es el backend (403 para un `USER`, regla de cierre del catálogo; capítulo 9.2).

- **`AdminLayout`**: un único `h1` «Administración» y tres pestañas, Películas, Series y Géneros. Como cada pestaña es una **ruta**, son enlaces (`NavLink` con `aria-current="page"`) dentro de un `<nav aria-label="Secciones de administración">`, no el patrón ARIA `tablist`. Ese patrón es para paneles que se muestran sin cambiar de URL, y con enlaces funcionan el botón «Atrás», abrir en otra pestaña y compartir la dirección.
- **`AdminMoviesPage`** (listado):
  - Tabla con portada pequeña (`MoviePoster`), título, año, duración, géneros y acciones «Editar X» y «Borrar X» (el nombre accesible incluye el título).
  - En móvil la tabla se compacta (año, duración y géneros bajo el título, y acciones solo con icono) para no provocar scroll horizontal.
  - Buscador por título con debounce de 300 ms (`useDebouncedValue`); cada búsqueda y página es una entrada de la caché (19.3), y la petición de la búsqueda anterior se cancela. Sin texto pide `/movies?sort=createdAt&direction=desc`; con texto, `/movies/search?title=…&sort=title`.
  - **Títulos parecidos:** con `approximate: true` (ninguna contiene el texto y el servidor devuelve las parecidas, ordenadas por parecido e ignorando `sort=title`), encima de la tabla sale «Ninguna película contiene «interstelar». Estas tienen un título parecido, de la más parecida a la menos (no van por orden alfabético).» (`ApproximateResultsNotice`; en Series, «Ninguna serie contiene…»), la región `role="status"` lo anuncia y el `<caption>` pasa a «Películas con un título parecido a «…»». El panel no tiene selector de orden: el aviso dice que el orden alfabético habitual no se aplica. El aviso habla de la búsqueda de los resultados **que se ven** (`resultsQuery` de `useAdminSearchList`, que guarda cada página con su búsqueda), no de la que se está pidiendo mientras tanto.
  - Paginación con «Anterior»/«Siguiente», «Página X de Y» y el total (`components/Pagination`). La búsqueda y la página viven en la URL (`?q=&page=`), así que recargar o volver atrás conserva el estado.
  - Estados de carga, vacío y error con reintento.
- **Borrar película**: `ConfirmDialog` («¿Borrar "Título"? También se quitará de las listas de todos los usuarios…»). Espera al servidor (no es optimista, porque es destructivo). Después avisa e invalida la caché de películas (19.3), lo que recarga la página actual (retrocede una si queda vacía) y pone al día los listados públicos. Un 404 significa que ya estaba borrada: se informa y se recarga.
- **`MovieFormPage`** (alta y edición, el mismo componente):
  - Campos: título, sinopsis (con contador de caracteres), duración, año, URL de portada, **«URL del vídeo (opcional)»**, **«URL de los subtítulos (opcional)»** (§15 ter.5), **«Tráiler de YouTube (opcional)»** y géneros (casillas en un `fieldset` con `legend`, cargadas con `useGenres`; al menos uno).
  - La validación en el cliente (`lib/movieValidation.ts`) replica **exactamente** las reglas y los mensajes del servidor, incluidas las de URL (capítulo 13.3). Los errores del servidor (`validationErrors`) se pintan junto a cada campo y el foco va al primero.
  - **Caracteres de control** (la regla de `ControlCharacters`, 13.3): el título no admite ninguno (`hasControlCharacters`, `/\p{Cc}/u`: «El título no puede contener caracteres de control») y la sinopsis solo el tabulador y los saltos de línea (`hasDisallowedMultilineControlCharacters`: «La sinopsis contiene caracteres de control no permitidos»; en series y episodios, «La descripción…», como en el servidor). U+200B y el resto de caracteres de formato (`Cf`) se aceptan. Se busca en el texto **recortado**, que es el que se envía: un tabulador o un salto en un extremo del título desaparece con el `trim` y el servidor nunca lo ve, así que marcarlo sería un error que el servidor no daría; uno en medio, o un NUL (que `trim` no quita), sí es error. Se comprueba después de la longitud, para dar un solo mensaje por campo. Las mismas funciones las usan `seriesValidation.ts` y `episodeValidation.ts` (la sinopsis del episodio, opcional, sigue la misma regla). En la práctica solo se cuelan pegando texto: un `<input>` no admite saltos de línea y el tabulador mueve el foco.
  - **404 al guardar**: puede faltar la película (en edición) o un género que otro administrador borró mientras se guardaba («Alguno de los géneros indicados ya no existe», el 404 de la carrera que el servidor traduce desde la clave foránea). El formulario muestra el mensaje del servidor tal cual, que dice cuál de los dos casos es (nunca un «Película no encontrada» fijo), conserva lo escrito y recarga los géneros para que desaparezca el borrado. Igual en series. Las violaciones de integridad que el servidor no esperaba ahora son 500 `INTERNAL_ERROR` (antes 409 `DATA_INTEGRITY_VIOLATION`, código retirado); el frontend nunca dependió de ese código y un 500 muestra el aviso genérico de error del servidor.
  - **Vídeo y tráiler son opcionales y distintos**: el vídeo es la película completa («Ver ahora»; solo `https://`), el tráiler, su avance de YouTube («Ver tráiler»; `validateTrailerUrl` de `lib/youtube.ts`, 21.4). Vacíos (o solo espacios) se envían como `null` (`optionalUrl`). El tráiler se envía como se escribió (`https://youtu.be/…` vale) y el servidor lo guarda normalizado, así que al volver a editar se ve como `https://www.youtube.com/watch?v=…`. Como con la portada, un vídeo o un tráiler guardados que ya no se admiten se marcan nada más abrir la edición.
  - **Vista previa de la portada**: se actualiza al escribir la URL, con un debounce de 400 ms, usando `MoviePoster` con un objeto película «borrador». Así se respeta la regla de que las imágenes salen siempre de un objeto película. Si la URL no es válida no se intenta cargar y se ve el respaldo.
  - En edición se carga `GET /api/movies/{id}` (un 404 muestra un mensaje con enlace al listado). Si no hay géneros, el formulario lo dice y enlaza a la pestaña Géneros.
- **`AdminGenresPage`**:
  - Alta arriba y lista con **renombrar en línea** (el campo sustituye al nombre; Escape cancela y el foco vuelve al botón) y «Borrar X» con confirmación.
  - Un 409 `GENRE_ALREADY_EXISTS` se muestra junto al campo. Cada fila dice cuántos títulos usan el género («12 películas y 5 series», «Sin películas ni series») y, **si alguno lo usa, «Borrar» no está disponible** (`Button inactive`, con una descripción accesible de por qué y qué hacer) y no abre la confirmación (revisión D-4: antes se ofrecía borrar y solo después llegaba el error). Los recuentos son una foto del momento: si entre la lectura y el borrado alguien asigna el género, el 409 `GENRE_IN_USE` se sigue mostrando en la fila, se vuelven a pedir los recuentos y el botón pasa a no disponible.
- **Foco bajo la barra fija.** La barra superior es `sticky` en todos los anchos. Cuando un formulario mueve el foco al primer error, el navegador podía dejar el campo justo debajo de la barra, tapado (incumple WCAG 2.2 · 2.4.11). `Navbar` publica su altura real en la variable CSS `--navbar-height` (`hooks/useHeightCssVariable`, con un `ResizeObserver`, porque su altura cambia con el ancho: 57 px desde 640 px y 105 px por debajo, con el buscador detrás de una lupa). `index.css` aplica `scroll-margin-top: calc(var(--navbar-height) + 2rem)` al contenido de `<main>` (no a los `<dialog>`, que van por encima de todo). Se descartó `scroll-padding-top` en `html` porque también desplazaba la página al enfocar los controles de la propia barra.
- **En móvil la barra se aparta al bajar y vuelve al subir** (`hooks/useHideOnScroll.ts`, revisión del frontend D-1): con `transform` (no mueve el contenido), 200 ms y sin deslizamiento con `prefers-reduced-motion`. **Nunca se aparta con el foco dentro** (`:focus-within`) ni con el menú de usuario abierto, y al entrar el foco aparece sin transición. `--navbar-height` sigue midiendo la barra entera, así que `scroll-margin-top` funciona igual. Se hizo en JavaScript y no con las *scroll-state queries* de CSS porque Safari de iOS aún no las admite. Arriba del todo mide 105 px (antes 165: el 20 % de la pantalla de un móvil); al leer, 0.
- **«Administrar» activo con solo el icono** (< 1024 px, donde el texto es `sr-only`): una raya de 2 px de color de acento bajo el escudo (`::after` con borde, que sigue viéndose con colores forzados de Windows), a la altura del subrayado de las pestañas. Antes solo cambiaba de color (incumplía WCAG 1.4.1).

### 20.8 Páginas Películas y Series con filtros (`pages/MoviesPage.tsx`, `pages/SeriesPage.tsx`)

`/peliculas` y `/series` son los destinos de «Películas» y «Series» en la barra. Las dos funcionan igual y comparten **todo** lo de los filtros (`lib/catalogFilters.ts`, `hooks/useCatalogFilters.ts`, `components/CatalogFilterBar.tsx`, `components/FilteredCatalogResults.tsx`); cada página indica su tipo (`CatalogKind`: `'movies'` o `'series'`) y decide solo qué pinta. Tienen **dos vistas**:

- **Sin filtros:** la estructura de la portada. Un h1 («Películas» o «Series»), el banner con el título más reciente (`HeroBanner` / `SeriesHeroBanner`), «Novedades» y filas por género (`buildCatalogRows`, con al menos 3 títulos sin contar el del banner). Debajo, «Mostrando N de M películas/series» con «Cargar más», y los estados de carga (esqueleto), vacío (según el rol, 20.9) y error.
- **Con algún filtro:** una **cuadrícula de resultados** (`FilteredCatalogResults`) del buscador de su catálogo, `GET /api/movies/search` o `GET /api/series/search`, con `genreId`, `releaseYear`, `sort` y `direction`. No filtra por título, porque eso ya lo hace el buscador de la barra. Tiene:
  - el recuento en una región `role="status"`, que existe en todos los estados (si no, el lector de pantalla no anunciaría el cambio);
  - «Cargar más» sin duplicados;
  - el vacío con «Quitar filtros» («No hay películas con estos filtros»; en series, distinto según el rol, ver 20.9);
  - el error, con «Reintentar».

Cada tarjeta es un enlace real a la **página propia del título** (`/peliculas/:id`, `/series/:id`): se puede abrir en otra pestaña, compartir y volver con «Atrás» (con los mismos filtros, porque están en la URL). El antiguo modal de detalle de película (`MovieDetailsModal`) se retiró el 2026-10-14.

**La barra de filtros** (`CatalogFilterBar`, un `<form>` «Filtrar películas» o «Filtrar series») tiene tres controles con su etiqueta: **Género** (`<select>` con «Todos los géneros», de `GET /api/genres`), **Año** y **Ordenar por**. «Quitar filtros» solo aparece si hay algún filtro y va **unido al desplegable de orden** (prop `trailing` de `SelectField`). Antes llevaba un margen fijo para alinearse con los controles: cuando bajaba solo de línea a 768 px, dejaba un hueco de 38 px. Ahora baja junto con el desplegable, y lo vigila un E2E (en las dos páginas). Si fallan los géneros, se dice junto a la barra con «Reintentar» y se puede seguir filtrando por año y orden.

- **¿Por qué el año es un campo de texto** (`inputmode="numeric"`) y no `type="number"` ni una lista?
  - Con `type="number"`, la rueda del ratón cambia el valor al desplazar la página, y además admite `e` y decimales.
  - Una lista tendría 213 opciones (1888–2100), y no hay endpoint de «años con títulos».
  - Se valida en el cliente con las mismas constantes que el backend (1888–2100, iguales para películas y series). El error («Escribe un año entre 1888 y 2100.») aparece al llegar a 4 cifras o al salir del campo, no mientras escribes «20…», y un año inválido no se aplica.

**Los filtros viven en la URL** (`?genero=<id>&anio=<año>&orden=<clave>`, **los mismos nombres en las dos páginas**). Así se pueden compartir, «Atrás» vuelve al filtro anterior, y los valores inválidos de la URL se ignoran sin romper la página. Las claves de orden son:

| Clave | Orden | En `/series` |
| :--- | :--- | :--- |
| `recientes` (por defecto, no se escribe en la URL) | `createdAt desc` | sí |
| `titulo-asc` / `titulo-desc` | Título A–Z / Z–A | sí |
| `anio-desc` / `anio-asc` | Año: más nuevas / más antiguas | sí |
| `duracion-asc` / `duracion-desc` | Duración: más cortas / más largas | **no** |

Cada catálogo solo ofrece los órdenes de la lista blanca de su controlador (`SORT_OPTIONS` en `lib/catalogFilters.ts`, frente a `MovieController.SORTABLE_FIELDS` y `SeriesController.SORTABLE_FIELDS`): una serie no tiene duración y `sort=duration` en `/api/series/search` sería un 400. Por eso `?orden=duracion-asc` en `/series` se ignora como cualquier otro valor desconocido, y `catalogFiltersToQuery` nunca manda un orden que su catálogo no admita.

**`useCatalogFilters(kind, …)`** guarda un borrador de los controles y lo pasa a la URL tras 300 ms, o al momento con Intro. El retraso se aplica **también a los desplegables**: en Windows, las flechas sobre un `<select>` cerrado disparan un `change` cada una, y sin espera recorrer los órdenes con el teclado dejaba una entrada de historial y una petición por flecha. **`useCatalogFilterBar(kind)`** lo junta con los géneros y con «Quitar filtros» (que lleva el foco al desplegable de género, porque el botón pulsado desaparece) y devuelve las propiedades listas para la barra: así las dos páginas no repiten esa conexión.

Un detalle que costó un bug: `setSearchParams` de React Router cambia de identidad con cada URL. Por eso, tras aplicar con Intro, se volvía a aplicar el borrador anterior y se deshacía el filtro. Lo evita la marca `handledDraft`, y hay un test que lo reproduce.

**Datos:** en cada página, las dos vistas usan una sola llamada a `usePagedCatalog` (`useMovieResults` en `hooks/useCatalog.ts`, `useSeriesResults` en `hooks/useSeriesCatalog.ts`), que acepta una `CatalogQuery` (`sort`, `direction`, `genreId`, `releaseYear`) y cambia de endpoint (`/movies` ↔ `/movies/search`, `/series` ↔ `/series/search`) según haya filtros. Los filtros forman parte de la clave de la caché (19.3; `/series/search` cuelga de la raíz `series`, así que editar una serie en el panel también lo pone al día): al cambiarlos la lista empieza en «cargando», la carga y el «cargar más» del filtro anterior se cancelan y una respuesta lenta suya nunca pisa la del nuevo; volver a un filtro ya visto lo pinta al instante. El pie «Mostrando N de M / Cargar más» es `LoadMoreFooter`, compartido con la portada.

**Tests:** `lib/catalogFilters.test.ts` (lógica pura de los dos catálogos), `pages/MoviesPage.test.tsx` y `pages/SeriesPage.test.tsx` (vistas, URL, espera, «Atrás», cuadrícula y vacíos por rol), y en Playwright `e2e/movies.spec.ts`, `e2e/series.spec.ts` («Series: filtros», contra el servidor real: la serie sin episodios nunca aparece aunque coincida) y `e2e/responsive.spec.ts` (las dos barras caben a 375, 768 y 1280 px).

### 20.8 bis Página de una película (`pages/MovieDetailPage.tsx` + `hooks/useMovieDetail.ts`) y cambios de página

- **`/peliculas/:id`**, como `/series/:id`: «Volver a películas», portada, datos, «Ver ahora» (solo si tiene vídeo), «Ver tráiler» (solo si tiene tráiler; principal si no hay vídeo, secundaria si lo hay; 21.4), «Mi lista», «Me gusta» (punto siguiente) y, solo para ADMIN (mientras carga el usuario se trata como USER), «Editar». Datos con TanStack Query en la clave `['movies', 'detail', id]`, dentro de la raíz `movies`: editar o borrar en el panel la invalida. Si la película ya estaba en un listado, se pinta al instante con esa copia (`placeholderData`), que nunca tapa un 404 ni un error. Un `:id` que no es un entero positivo seguro es «Película no encontrada» sin hacer petición.
- **«Me gusta»** (`components/LikeButton.tsx` + `hooks/useLikes.ts`), en `/peliculas/:id` y `/series/:id`, justo después de «Mi lista». Son dos cosas distintas y se ven distintas: «Mi lista» es lo que quieres ver (`+`/✓, «Mi lista»/«En mi lista»); «Me gusta» es lo que viste y te gustó (corazón, «Me gusta»/«Te gusta», relleno con el token `like` cuando está activo) y alimenta las recomendaciones del inicio (20.1). Secundaria (`outline`), como «Mi lista»: la acción principal sigue siendo «Ver ahora» o «Ver tráiler». No está en las tarjetas de las filas: un corazón en cada póster sería ruido y se pulsaría sin querer al desplazar. **Accesibilidad:** botón de alternar con `aria-pressed`; nombre = texto visible + título («Me gusta — Interstellar», «Te gusta — Interstellar»), que empieza por lo que se ve (WCAG 2.5.3); el estado no depende solo del color (cambia el texto). Mientras su petición está en curso, `aria-disabled` y no `disabled` (con `disabled` Chromium quita el foco del botón) y los clics se ignoran. **Datos:** `GET /api/users/me/likes/movies` y `/series` (la más reciente primero; series solo con episodios), juntas en UNA entrada `['likes']` con `fetchTitleLists` (`lib/titleLists.ts`, compartida con «Mi lista»: si falla una, error para las dos). **Un hook y no un proveedor:** «Mi lista» la usan casi todas las pantallas y se carga al entrar (`AppShell`); los «Me gusta» solo la página de un título y el perfil, así que un proveedor costaría dos peticiones en cada visita a la portada. La caché ya es el estado compartido, y lo que está en vuelo se lee de la caché de mutaciones (`useMutationState` con la clave `['likes', 'toggle']`), no de un estado del componente: salir de la página y volver con un cambio a medias no deja pulsar dos veces. **Cambio optimista**, como «Mi lista» (20.2): `PUT`/`DELETE /api/users/me/likes/{movies|series}/{id}`, los dos 204 e **idempotentes**; `onMutate` corta un refresco en vuelo y cambia la caché; `onSuccess` reafirma el estado confirmado y avisa («Te gusta «X». Lo tendremos en cuenta para recomendarte títulos parecidos.» / «Ya no te gusta «X».»); `onError` deshace solo ese título y avisa del motivo; un **404 al dar «Me gusta»** es que el título ya no existe (o la serie ya no tiene episodios, indistinguible para un usuario): ««X» ya no está en el catálogo, así que no se ha guardado tu «Me gusta».» (película) / ««X» ya no está disponible…» (serie), y se invalida su detalle, que pasa a «no encontrada»; `onSettled` descarta las recomendaciones y marca la lista como anticuada sin pedirla. Pulsar mientras la lista carga (o tras un error de carga) es seguro: el botón dice «Me gusta», el `PUT` es idempotente y al terminar se vuelve a pedir la lista. Con la sesión ya cambiada al responder, no se avisa ni se toca nada. Tests: `components/LikeButton.test.tsx`, casos en `pages/MovieDetailPage.test.tsx` y `SeriesDetailPage.test.tsx`, `serverCache.test.tsx` (sin datos del usuario anterior) y `e2e/likes.spec.ts` (teclado y 375 px incluidos).
- **Maquetación (también la de `/series/:id`).** La cabecera es el `FeaturedBanner` de la portada con `layout="page"`: el fondo desenfocado sigue de borde a borde, pero el contenido va en un contenedor centrado `max-w-6xl` (`DETAIL_CONTAINER_CLASS` en `components/bannerGridStyles.ts`, el mismo ancho que `/perfil` y el panel), con un póster mayor (`DETAIL_POSTER_SIZE_CLASS`) y la columna de texto ocupando lo que deja el póster (la sinopsis, a ≤65 caracteres por línea). Antes, en escritorio, todo quedaba en una franja a la izquierda y más de media pantalla vacía: en la portada el banner se alinea a la izquierda con las filas que tiene debajo, pero aquí no hay filas. Debajo va la **ficha** (`components/FactSheet.tsx`: `<section>` «Ficha» con un `<dl>`; solo datos de la API, nunca un valor vacío): en una película, «Estreno», «Duración», «Géneros» como enlaces a `/peliculas?genero=…` (`components/GenreLinks.tsx`, con `catalogByGenrePath` de `lib/catalogFilters.ts`) y «En el catálogo desde» (`formatAddedDate` en `lib/catalog.ts`, en UTC como «Miembro desde»), en banda bajo una línea; en una serie, «Emisión» («Desde 2021» si no tiene año de fin; «2021–2027» si lo tiene), «Estado» (`isOnAir` en `lib/series.ts`: «En emisión» si no hay año de fin **o si es futuro** —el backend admite hasta 2100—; «Finalizada» solo si ya ha llegado; el año actual es un parámetro para poder probarlo; lo usan también el banner y el panel), temporadas, episodios, géneros como enlaces a `/series?genero=…` (el mismo `GenreLinks`: desde una serie se sigue explorando series, no películas) y la fecha, en una tarjeta lateral junto a los episodios desde `lg` (`SERIES_BODY_GRID_CLASS`) y debajo de ellos en móvil y tableta. El esqueleto de carga (`DetailSkeleton`, en `components/CatalogSkeleton.tsx`) usa las mismas constantes, así que nada salta al llegar los datos. Tras la ficha, la fila «Películas similares» (punto siguiente). Lo vigila `e2e/responsive.spec.ts` («Pantalla ancha» a 1440 y 1920 px: mismo margen a los dos lados).
- **Imagen de fondo (`backdropUrl`, V16; `FeaturedBanner`).** Sin ella, todo como antes (portada desenfocada y póster).
  - **Desde `md`, con fondo:** la imagen se ve nítida y **no se monta el póster lateral**. La imagen ya es la del título, el cartel taparía justo la parte nítida y así solo hay una imagen con `fetchpriority="high"` (LCP). Ocultarlo con CSS no basta, porque una `<img>` con `display: none` se descarga igual: lo decide `hooks/useMediaQuery.ts` (`useSyncExternalStore`, así que el primer pintado ya sale bien y no salta).
  - **En móvil se ve como antes** y el fondo ni se descarga: a 375 px el banner es más alto que ancho y una imagen 16:9 quedaría ampliada unas 2,5 veces, otra vez borrosa y casi toda bajo el velo.
  - Mismo alto que con póster (`BANNER_/DETAIL_BACKDROP_MIN_HEIGHT_CLASS` en `bannerGridStyles.ts`), para no saltar desde el esqueleto. Ese mínimo va en la **columna de texto** (que ocupa el sitio del póster), no en la rejilla: la rejilla lleva el relleno vertical y, con `border-box`, el mínimo lo incluía, así que el banner salía ~6rem más bajo (lo midió `frontend` en el navegador; jsdom no mide alturas). **Si el fondo falla, vuelve a la composición de siempre.**
  - **Contraste:** velo `bg-canvas/72` entre `md` y `lg`; desde `lg`, uno uniforme del 30 % más uno lateral del 60 % que cubre hasta donde puede llegar la columna de texto (limitada a `max-w-2xl`). En el peor caso (zona blanca pura), el fondo tras el texto nunca es más claro que en el modo desenfocado (título 7,6:1, género 4,9:1; el cálculo está comentado en el componente).
  - Las tarjetas, «Seguir viendo», el historial y el buscador siguen con el póster vertical.
  - **Panel:** «Imagen de fondo (horizontal, opcional)» en películas y series, con vista previa apaisada (`pages/admin/WideImagePreview.tsx`), e «Imagen del episodio (opcional)» en el diálogo del episodio. El cuerpo del alta y de la edición siempre lleva el campo (a `null` si está vacío), porque el `PUT` sin él lo borraría. La validación replica los mensajes del backend sobre una regla común (`validateCoverLikeUrl`).
- **«Películas similares» y «Series similares»** (un solo componente para los dos tipos: `components/SimilarTitlesRow.tsx` con `kind="movies"` o `kind="series"`, y `hooks/useSimilarTitles.ts`; los textos y la tarjeta, `MovieCard` o `SeriesCard`, salen de una tabla tipada por tipo, sin conversiones forzadas). En series, la fila va al pie de `/series/:id`, debajo de la rejilla de episodios y ficha, con la clave `['series', 'similar', id, { limit }]` (la invalidan los cambios de series, episodios y géneros; una serie que se queda sin episodios desaparece de la fila); como el detalle de una serie nunca enseña una copia provisional, la fila se pide en cuanto llega el detalle y, al pulsar una similar, la página pasa por su silueta (no se pinta al instante como en películas). Lo que sigue describe películas, y vale igual para series: al pie de la página, en el mismo contenedor centrado que la ficha, la `MovieRow` de la portada (mismas tarjetas, enlaces a `/peliculas/:id`, flechas solo si la fila desborda) con un `<h2>` «Películas similares». Pide `GET /api/movies/{id}/similar?limit=12` (`SIMILAR_MOVIES_LIMIT`; el servidor admite 1–24) y pinta el array **en el orden en que llega** (el servidor ya ordena por géneros en común y excluye la propia película). Clave `['movies', 'similar', id, { limit }]`, bajo la raíz `movies`: editar o borrar una película o renombrar un género en el panel (`keysAffectedBy`) la vuelve a pedir. **Solo se pide con la película confirmada por el servidor**: `useMovieDetail` devuelve `confirmed`, falso mientras se enseña la copia provisional de un listado (`placeholderData`) y en «no encontrada», así que un 404 de la película no llega a pedir similares. Estados: cargando → `RowSkeleton` («Cargando películas similares...»; su cabecera reserva ya desde `md` la altura de las flechas, como `PosterRow`, para no saltar); **lista vacía o 404 → no se pinta nada**, ni el título (un encabezado sin tarjetas prometería algo que no hay); error (red, 5xx, 429...) → `ErrorState compact` «No se pudieron cargar las películas similares» con «Reintentar», que solo repite la fila: la película sigue en pantalla (al pulsarlo, el foco pasa al contenedor de la fila, enfocable por código; ver 21.1). Sin `placeholderData` propio: al pulsar una similar, la fila pasa a cargando y nunca enseña las de la película anterior (que pueden incluir la nueva). A cambio, `findCachedMovie` también busca en estos arrays, así que **la película pulsada se pinta al instante** con la copia de la fila; el cambio de `pathname` hace que `RouteChangeFocus` suba el scroll y lleve el foco a `<main>` (la tarjeta pulsada desaparece en el mismo render, así que el foco no se queda en ella). Mismo texto para USER y ADMIN. Tests: `components/SimilarMoviesRow.test.tsx` (URL exacta, orden, estados, copia provisional, invalidación y navegación con foco y scroll), `hooks/useMovieDetail.test.tsx` (`confirmed` y la búsqueda en arrays), `lib/queryKeys.test.ts` y el bloque «Películas similares» de `e2e/movies.spec.ts` (el catálogo sembrado da un resultado exacto sin depender del desempate: «Dune: Parte Dos» tiene los tres géneros y exactamente 12 películas comparten dos con ella).
- **Nombres accesibles sin `sr-only` pegado al texto.** El enlace de un género se anuncia «Drama, ver todas las películas del género» (o «…las series del género» en la ficha de una serie) con `aria-label` (empieza por el texto visible, WCAG 2.5.3). Con el patrón anterior (texto visible + `<span class="sr-only">, ver todas…</span>`) Chromium leía «Drama **,** ver…»: el `sr-only` lleva `position: absolute`, el navegador lo trata como bloque y separa su texto con un espacio. jsdom no aplica CSS y no lo ve, así que **esto solo se prueba en Chromium real** (`toHaveAccessibleName` o `toMatchAriaSnapshot` en Playwright: `e2e/movies.spec.ts`, `series.spec.ts`, `profile.spec.ts`, `admin.spec.ts`). Donde `aria-label` no vale (un `<li>` o un `status`, como «Géneros de tu lista» del perfil y `Pagination`), lo visible va con `aria-hidden` y la frase entera en un único `sr-only`.
- **«Editar» vuelve al título (película o serie).** Las dos páginas lo tienen, solo para ADMIN, con el nombre accesible «Editar Interstellar». El enlace pasa `state={{ returnTo: moviePath(id) }}` (o `seriesPath(id)`) y `getReturnTo` (`pages/admin/adminPaths.ts`) solo acepta como vuelta el listado de **su** panel o la página exacta de **ese** título (lista blanca: ni otra película u otra serie, ni `/series/4?temporada=2`, ni una URL externa; nada de redirecciones abiertas). Es una sola función para los dos formularios: cada uno le pasa su listado y su página, así que el de series no acepta la página de una película y al revés. El formulario dice entonces «Volver a la película» / «Volver a la serie» (arriba y junto a «Guardar»). Diferencia: la película **vuelve sola al guardar**; la serie **se queda en la edición** (es donde se gestionan sus episodios, 20.7) y se vuelve a mano. Si la página del título ya no se puede ver (la película o la serie no existe, o a la serie se le acaban de quitar todos los episodios y queda oculta), la vuelta es al listado: volver daría otro «no encontrada».
- **«Volver a películas» / «Volver a series»** (`components/BackLink.tsx`): enlace discreto (texto pequeño con flecha, sin caja de botón) en su propia fila **encima** del póster y del `<h1>`, dentro del banner (prop `backLink` de `FeaturedBanner`) para que el fondo desenfocado siga llegando hasta la barra superior. Es un enlace a la sección y no `navigate(-1)`: sirve justo cuando el historial no ayuda (enlace compartido, marcador, se viene de la portada o de «Mi lista»), dice adónde lleva y se abre en otra pestaña; para volver a una búsqueda filtrada, «Atrás» la conserva. Color `text-white/85` (y no `text-muted`) porque va sobre el fondo del banner, donde ese blanco ya tiene calculado su contraste en el peor caso (6,0:1). Área táctil de 44 px. Su fila (`DETAIL_BACK_ROW_CLASS`) la reproduce el esqueleto, y la rejilla de la página (`DETAIL_BANNER_GRID_CLASS`) lleva por eso menos relleno arriba que la del banner de la portada (las dos parten de una base sin relleno vertical, para no tener dos `pt-*` en el mismo elemento). No sale en «no encontrada», que ya ofrece «Ver todas las películas/series». Tras un cambio de página es **la primera parada del tabulador** en el contenido (el foco va a `<main>`, ver el punto siguiente), antes de la primera acción («Ver ahora», o «Ver tráiler» si no hay vídeo).
- **Acciones en móvil** (`FeaturedBanner`): fila flexible que se parte (`flex flex-wrap`), con dos reglas. **Ningún texto se parte en dos líneas** (`*:min-w-max`: cada acción mide al menos lo que su texto). **De dos en dos o a todo el ancho, nunca con un hueco**: bajo `sm`, cada acción parte de media fila (`max-sm:*:basis-[calc(50%-0.375rem)]`) y crece para llenar la suya (`max-sm:*:grow`); si dos caben, quedan a partes iguales, y si una no cabe en media fila o se queda sola, baja a su propia fila y la ocupa entera. Como el número de acciones cambia (de una a cinco según vídeo, tráiler, «Me gusta» —solo en la página de un título— y rol; con las cinco de un administrador en «Dune: Parte Dos», a 375 px quedan de dos en dos y «Editar» sola a todo el ancho), lo decide el CSS según lo que mide cada texto y no cada página contando botones. Antes era una rejilla de dos columnas con `[&>*:last-child:nth-child(odd)]:col-span-2`, que no sabía de textos largos: a 375 px «Más información» no cabía en media fila y se partía en dos líneas (incidencia QA trailer-7); ahora, con las cuatro del banner, queda «Ver ahora | Ver tráiler», «Mi lista» y «Más información», y desde ~400 px de dos en dos. Desde `sm`, todas en línea con su ancho natural. No se debe meter entre las acciones nada invisible (un `<dialog>`, un texto oculto): ocuparía sitio; el diálogo del tráiler va en un *portal* a `<body>`, y un texto que acompañe a las acciones va aparte, en la prop `actionsNote` (debajo; ver 20.9). Lo vigila `e2e/trailer-layout.spec.ts` (a 320, 375, 768, 1280 y 1920 px: filas, anchos, una sola línea por acción y sin desplazamiento horizontal).
- **Al cambiar de página** (`components/RouteChangeFocus.tsx`, en `App`): en un `useLayoutEffect` que solo corre cuando cambia el `pathname`, sube el scroll arriba **salvo en «Atrás»/«Adelante»** (`POP`, donde el navegador restaura la posición) y lleva el foco a `<main id="contenido">` con `preventScroll` (si la página nueva ya puso el foco dentro de su `<main>`, lo respeta). Antes, al abrir una película desde lo bajo de `/peliculas`, en móvil se entraba a mitad de página, y el foco caía en `<body>`, con lo que un lector de pantalla no anunciaba la página nueva. Los cambios solo de búsqueda (filtros, temporada) no mueven nada. Se eligió el `<main>` y no el `<h1>` porque el `<h1>` aún no existe (o cambia) mientras la página carga.

### 20.9 Estados vacíos según el rol

Un estado vacío tiene que **decir la verdad a quien lo lee**. El caso que lo motivó: un administrador creó 15 series sin episodios (ocultas por diseño) y `/series` le decía «Todavía no hay series… echa un vistazo a las películas». Para él era falso y no explicaba nada. Desde entonces:

- **`/series` y `/peliculas` vacías:**
  - Al **usuario** le dicen «Todavía no hay series/películas. Cuando se publiquen aparecerán aquí.», con «Ir al inicio».
  - Al **administrador** le explican el motivo («las series solo aparecen cuando tienen al menos un episodio») y le ofrecen «Gestionar series/películas», que lleva al panel.
- **`/series` con filtros y sin resultados:** los dos roles ven «Quitar filtros». Al **usuario** se le dice «No hay series con estos filtros» y que pruebe con otro género u otro año o los quite (no «para ver todas»: el catálogo podría estar vacío, y el texto debe ser verdad siempre). Al **administrador**, «No hay series **visibles** con estos filtros» y que las series sin episodios no aparecen aunque coincidan: es justo la duda que tendría al no ver una serie que sabe que creó (el buscador del servidor también las excluye). Por eso el administrador tiene además **«Gestionar series»** (acción secundaria, `outline`, después de «Quitar filtros»; prop `emptySecondaryAction` de `FilteredCatalogResults`): lleva al panel, donde están esas series ocultas y se les añaden episodios. En `/peliculas` no hay títulos ocultos, así que el texto es el mismo para los dos y no hay acción secundaria.
- **Fila «Series» de la portada:** para un usuario, si no hay series visibles, no se pinta. Un administrador ve en su lugar una sola línea que explica por qué los usuarios no la ven, con «Gestionar series».
- **Portada sin películas:** delega en la fila «Series» si las hay. Solo si no hay nada se muestra «El catálogo está vacío» (con su versión para administradores).
- **Recomendaciones sin base y «Tus gustos» vacío** (20.1 y 20.10 bis): el mismo texto para los dos roles, porque un ADMIN también tiene gustos y «Me gusta». La tarjeta del inicio solo sale si la portada tiene películas y hay al menos 3 géneros elegibles (si no, llevaría a un selector imposible), y el editor con menos de 3 lo dice (hablando de títulos *visibles*, verdad también para un ADMIN con series sin episodios) y solo ofrece «Cancelar» (en la bienvenida, «Continuar»).
- **`/series/:id` con 404:** el administrador lee además que una serie sin episodios solo se ve en el panel. El texto no confirma que la serie exista.
- **Un título sin vídeo ni tráiler** (`components/NothingToWatchNote.tsx`, bajo las acciones con la prop `actionsNote` de `FeaturedBanner`; incidencia QA trailer-5). Sin vídeo no hay «Ver ahora» y sin tráiler no hay «Ver tráiler», así que la cabecera se quedaba con «Mi lista» (y «Editar») sin que nada explicara por qué. Ahora un texto breve lo dice:
  - Al **usuario** (y mientras carga el rol): «Todavía no está disponible para ver.». Es verdad, no promete fecha ni manda a otra página donde tampoco podría hacer nada.
  - Al **administrador**, qué falta y dónde se añade: en `/peliculas/:id`, «No tiene vídeo ni tráiler: puedes añadirlos desde «Editar».»; en `/series/:id` (sin tráiler y sin ningún episodio con vídeo), «No tiene vídeo ni tráiler: añade el tráiler o el vídeo de los episodios desde «Editar».» (el formulario de la serie tiene los dos); en el banner de la portada, que no tiene «Editar», «No tiene vídeo ni tráiler: puedes añadirlos desde su página, con «Editar».».
  - El banner de `/series` no lo lleva: su listado no trae los episodios (no sabe si hay vídeo). Por eso su acción principal es siempre **«Más información»** (enlace a la página de la serie, nombre accesible «Más información sobre <título>», como el del banner de películas) y no «Ver episodios»: tras la V6 ningún episodio de ejemplo tiene vídeo propio (los tráileres pasaron a `trailerUrl`) y «Ver episodios» se leía como «reproducir». «Más información» es verdad tenga la serie vídeo o no. Tests: `SeriesHeroBanner.test.tsx`, `SeriesPage.test.tsx` y los E2E que entran a una serie desde el banner.
  - Va **fuera** de la rejilla de acciones (no ocupa el sitio de un botón) y en `text-white/75`, no en `text-muted`: va sobre el fondo desenfocado del póster, donde en el peor caso calculado (gris ≈85) `muted` da 2,4:1 y `white/75` 5,1:1 (WCAG AA). Tests en `HeroBanner.test.tsx`, `MovieDetailPage.test.tsx` y `SeriesDetailPage.test.tsx` (por rol, rol cargando, con vídeo o tráiler no hay aviso, fuera de las acciones) y en `e2e/trailer-layout.spec.ts`.
- **«Mi lista»:** cada sección vacía solo ofrece «Explorar películas/series» si de verdad hay algo visible allí. `hooks/useCatalogPresence` lo pregunta pidiendo una página de tamaño 1 al mismo endpoint que usa la página de destino. Así ningún botón lleva a otra página vacía.

**Reglas que se comprobaron en todos los estados vacíos:**

1. Que el texto sea verdad para cada rol.
2. Que título, descripción y botón hablen de lo mismo.
3. Que el botón lleve a un sitio útil, nunca a otra página vacía.
4. Que explique qué hacer o por qué.

Mientras se carga el usuario, se trata como usuario normal (falla cerrado). En los tests, `src/test/UserStatusProbe` espera a que el rol esté confirmado antes de comprobar el texto.

**Enlaces:** el estado vacío de la sección «Películas» de «Mi lista» lleva a `/peliculas`. El vacío general de «Mi lista» lleva a la portada, que mezcla películas y series.

### 20.10 Perfil (`pages/ProfilePage.tsx`, `components/profile/`, `lib/profile.ts` + `lib/avatars.ts`)

`/perfil` responde a «¿quién soy y qué he guardado?». Se llega desde **«Mi perfil»** en el menú de usuario de la barra (no está en la fila de navegación principal, que ya va justa de ancho). Es una ruta privada dentro de `AppShell`, como «Mi lista».

**De dónde sale cada dato.** El usuario (nombre, correo, rol y fecha de alta) viene de `useAuth()` (`GET /api/users/me`), las películas y series de la lista de `useFavorites()`, que `AppShell` ya cargó, la sección «Tus gustos» de `useFavoriteGenres()` (`GET /api/users/me/genres`, ver 20.10 bis) la sección «Te gusta» de `useLikes()` (`GET /api/users/me/likes/movies` y `/series`), y lo visto de `useWatchStats()` (`GET /api/users/me/watch-stats`) y `useWatchHistory()` (`GET /api/users/me/watch-history?limit=12`), que salen del progreso del reproductor (cap. 15 ter); las escrituras son las de «Editar perfil», abajo, y las de «Tus gustos». No hay suscripción ni idioma: el modelo de datos no tiene planes, y **no se inventan datos** para que la pantalla se parezca a un diseño.

**Qué enseña:**

- *Cabecera:* el avatar (`components/UserAvatar.tsx`: el icono elegido o la inicial; ver «Icono de perfil» abajo), el rol (en mayúsculas con CSS `uppercase`, para que el lector de pantalla lea «Administrador» y no deletree), el nombre (el `<h1>`), «Miembro desde octubre de 2026» (formateado en UTC: la API da un instante UTC y, sin fijar la zona, un alta a las 00:30 del día 1 podría salir en el mes anterior), «Panel de administración» (solo `isAdmin`) y «Cerrar sesión». No hay un botón «Editar perfil» genérico: cada dato se cambia en su fila de «Cuenta».
- *Estadísticas:* películas en la lista, series en la lista y géneros distintos. Son una lista de descripción (`dl`): pares etiqueta → valor. Solo se pintan con la lista ya cargada; con la lista cargando, un «0» sería falso. Al lado (apiladas por debajo de `lg`), **las cifras de lo visto** (`components/profile/WatchStatsSummary.tsx`, `<h2>` solo para lectores «Resumen de lo que has visto»): «Películas vistas», «Episodios vistos» (vista = terminada **alguna vez**, ≥95 %, la misma regla que la marca «Visto»: no se pierde al volver a verla, §15 ter.6) y «Tiempo visto (aprox.)». Una franja propia porque es otra fuente con sus propios estados: mientras carga, una silueta del mismo alto (nunca un «0» falso); si falla, un error de una línea con «Reintentar». El tiempo es una **estimación del servidor** (por título, la duración si lo terminó y la posición a la que llegó si no: solo se guarda el último punto, así que no cuenta lo que se vuelve a ver ni lo que se rebobina; lo visto cuenta entero aunque se esté volviendo a ver), así que se redondea hacia abajo y lo dice la etiqueta: «45 min», «1,5 h», «12 h», «<1 min» (`formatWatchedTime` en `lib/watchHistory.ts` da la forma corta y la que se lee: «menos de 1 minuto»).
- *Cuenta* (`components/profile/AccountCard.tsx`): nombre, icono de perfil, correo y contraseña. El nombre, el icono y la contraseña tienen un botón «Cambiar» (nombre accesible «Cambiar nombre» / «Cambiar icono de perfil» / «Cambiar contraseña») que abre su formulario en línea (solo uno a la vez; al cerrarse, el foco vuelve a su «Cambiar»); la fila del icono enseña el avatar pequeño y su nombre («Gato», «Tu inicial»); el correo dice «No se puede cambiar: es el dato con el que inicias sesión.» (decisión del autor: es el `subject` del JWT y cambiarlo sin verificar el correo nuevo abriría la puerta a robos de cuenta). La contraseña no se muestra («No se muestra por seguridad.»): ya no hay puntos, que parecían un campo editable.
- *Sesiones* (`components/profile/SessionsCard.tsx`): «Cerrar sesión en todos los dispositivos».
- *Géneros que más guardas* (antes «Géneros de tu lista» y antes «Tus géneros»; renombrada para que no se confunda con «Tus gustos», revisión D-7): los 6 más frecuentes de la lista con su recuento. `countGenres` cuenta **por id de género** (no por nombre) y cada título cuenta una vez por género; orden: recuento descendente, nombre e id.
- *Tus gustos* (`components/profile/FavoriteGenresSection.tsx`, a todo el ancho bajo las tarjetas, para USER y ADMIN): los géneros favoritos que el usuario elige para sus recomendaciones; ver 20.10 bis.
- *De tu lista:* hasta 5 títulos, primero películas (`FavoritesContext` las da de más reciente a más antigua) y después series, con el enlace «Ver toda mi lista». Reutiliza `MovieCard` y `SeriesCard`.
- *Te gusta* (`components/profile/LikedTitlesSection.tsx`, al final): lo que viste y te gustó (los «Me gusta» de 20.8 bis; distinto de «Mi lista», que es lo que quieres ver). Junto al `<h2>`, «N títulos · lo más reciente primero»; debajo, un grupo por tipo («Películas (N)», «Series (N)»; un grupo vacío no se pinta) con tarjetas pequeñas (`MovieCard`/`SeriesCard` en una rejilla de 3/4/6 columnas), cada una enlazada a su página, en el orden del servidor (por fecha del «Me gusta», que la API no expone: por eso no se mezclan los dos tipos). **Tope de 12 por tipo** (`LIKED_PREVIEW_LIMIT`: filas completas a 375, 640 y 768+ px); si hay más, «Mostrar las N películas» / «Mostrar menos» (`aria-expanded` + `aria-controls`) despliega el resto aquí mismo: no hay página aparte (decisión del autor). Estados propios: cargando («Cargando lo que te gusta...», `role="status"`), error (`ErrorState compact` «No se pudo cargar lo que te gusta» con «Reintentar»; el foco se queda en el contenedor de la sección) y vacío: «Todavía no te gusta ningún título» + «Cuando veas una película o una serie que te guste, pulsa «Me gusta» en su página. Aquí la verás, y en el inicio te recomendaremos títulos parecidos.», **el mismo texto para USER y ADMIN** (los dos tienen sus «Me gusta»). Sin botón: el camino es la página de un título (las tarjetas de «De tu lista» o las secciones de la barra) y repetir el «Explorar películas» de «Géneros de tu lista» serían dos botones iguales en la misma pantalla. Un «Me gusta» dado en otra pantalla aparece aquí al momento (misma entrada de la caché), el primero. Las estadísticas de la cabecera siguen siendo de «Mi lista».
- *Vistos recientemente* (`components/profile/WatchHistorySection.tsx`, entre «De tu lista» y «Te gusta»): lo último que has visto, terminado o no, hasta 12 títulos (una entrada por película y **una por serie**, la de su último episodio tocado; también los que ya no tienen vídeo: es historial). Rejilla compacta como «Te gusta»; cada tarjeta es un único enlace **a la página del título** (no al reproductor: para retomar ya está «Seguir viendo»; un episodio lleva a su serie en su temporada, `/series/{id}?temporada=N`), con la portada, el nombre (en un episodio, la serie y «T1:E2 · título») y la barra con «Quedan 40 min» o «✓ Visto» (si lo está volviendo a ver: «✓ Visto» y debajo «Quedan 34 min»; sale de `watched`). Vacío, igual para USER y ADMIN: «Aún no has visto nada» + «Cuando reproduzcas una película o un episodio en StreamBox, aparecerá aquí con lo que llevas visto.» con «Elegir una película» y «Elegir una serie» (`ExploreLink`: solo si hay catálogo). Error con «Reintentar» y carga con silueta. **«Quitar de Seguir viendo» lo quita también de aquí y de las cifras** (es la misma fila de progreso; el aviso al quitar lo dice: «… ya no está en Seguir viendo ni en lo que has visto…»). El guardado del reproductor y «Quitar» invalidan `progress.history` y `progress.stats`.

**Editar perfil.** Cuatro acciones, cada una con su estado de envío, éxito y error, y ninguna cierra la sesión por un 400 (solo un 401 sin arreglo, que gestiona `apiFetch`):

- *Nombre* (`UsernameForm`, `PATCH /api/users/me` con **solo** `{username}`): se normaliza como el servidor (`normalizeUsername`: recorta y reduce espacios) y se valida la longitud 3–50 (`usernameError`, compartida con el registro). Si no cambia, se cierra sin petición. Con el 200, `updateUser` de `AuthContext` sustituye el usuario por el de la respuesta: la cabecera y la barra cambian al instante, sin volver a pedir `/users/me`. El 409 `USER_ALREADY_EXISTS` y el 400 con `validationErrors.username` van junto al campo (con el foco); lo demás, en un aviso del formulario. Aviso: «Nombre de usuario cambiado a «X».». **No se avisa a las demás pestañas**: el canal `session-changed` les haría vaciar la caché y mostrar «Comprobando tu sesión...» por un dato cosmético (los permisos los decide el servidor); lo verán al recargar.
- *Icono de perfil* (`AvatarForm`, `PATCH /api/users/me` con **solo** `{avatar}`): ver el apartado siguiente. El contrato del servidor (ausente / `null` / clave, y el 400) está en 13.3.
- *Contraseña* (`PasswordForm`, `PUT /api/users/me/password` con `{currentPassword, newPassword}`): actual, nueva y repetición, validadas antes de enviar con `validatePasswordChange` (actual obligatoria, 12–64, distinta de la actual, repetición igual: así no se gastan los 5 intentos). `CURRENT_PASSWORD_INCORRECT` va junto a «Contraseña actual», cada `validationErrors` junto a su campo y el 429 muestra «Demasiados intentos de cambiar la contraseña. Podrás volver a intentarlo en N.» (neutro: en esa ruta hay dos límites con el mismo `code`, 5 fallos de la contraseña actual y 10 intentos en total, ver 11.5) con el botón «Reintentar en N» (`useCountdown`, como el login). Con el 204 llegan cookies nuevas y esta sesión sigue; aviso: «Contraseña cambiada. Se han cerrado tus sesiones en otros navegadores y dispositivos; en este sigues dentro.» («otros navegadores» y no «otras sesiones»: las pestañas de este navegador comparten las cookies nuevas y siguen dentro).
- *Todos los dispositivos* (`logoutAll` de `AuthContext` → `logoutAllOnServer` de `lib/logout.ts`, `POST /api/auth/logout-all`): `ConfirmDialog` (ahora con `busyLabel` y `error`) con el foco en «Cancelar». Con el 204, como el logout: sesión cerrada, aviso a las demás pestañas, `/login` y «Se ha cerrado la sesión en todos tus dispositivos.». Con 500/red el servidor no ha borrado las cookies: la sesión sigue y el diálogo queda abierto con el motivo para reintentar (sin reintento automático, a diferencia del logout).

**Icono de perfil (avatares predefinidos).** El servidor guarda en `users.avatar` solo una **clave** (`rocket`, `ghost`, `cat`, `dog`, `star`, `flame`, `leaf`, `moon`, `sun`, `zap`, `music`, `crown`) o `null` (= la inicial, como siempre), y la devuelve en `UserResponse.avatar`. Qué dibujo y qué color corresponde a cada clave lo decide el frontend (`lib/avatars.ts`): iconos de `lucide-react` (ya era dependencia; SVG en línea, sin pedir imágenes a la red) con un nombre en español («Cohete», «Fantasma», «Gato», «Perro», «Estrella», «Llama», «Hoja», «Luna», «Sol», «Rayo», «Música», «Corona»).

- *Colores y contraste:* icono del tono 200 de Tailwind sobre un círculo macizo del tono 900 del mismo color (blue, violet, pink, teal, yellow, red, green, indigo, orange, cyan, fuchsia, amber). WCAG 1.4.11 pide 3:1 para un gráfico que informa; todos dan entre 6,94:1 y 7,93:1 (calculado desde los `oklch` de Tailwind v4 convertidos a sRGB; cifras por color en el comentario de `lib/avatars.ts`). Como el fondo es macizo, no depende de la superficie de debajo. La inicial conserva el acento sobre `accent/10`: 7,38 sobre `canvas`, 6,61 sobre `surface` y 6,14 sobre `surface-raised`. Las clases van escritas enteras en el código (`bg-pink-900 text-pink-200`): Tailwind no ve las que se construyen con plantillas.
- *Clave desconocida:* `getAvatar` devuelve `null` y se pinta la inicial (si el backend añade un avatar antes que el frontend, nada se rompe). La búsqueda usa un `Map`, no un objeto: con un objeto, `"constructor"` o `"__proto__"` devolverían algo del prototipo.
- *Dónde se ve:* en el botón «Menú de usuario» de la barra (mientras el usuario carga o si falla, el icono genérico de siempre, no una inicial inventada), en la cabecera de `/perfil` y en la fila de «Cuenta». Siempre decorativo (`aria-hidden`): al lado ya hay un nombre (el del botón, el `<h1>`, el texto de la fila). `UserAvatar` admite `decorative={false}` (imagen con nombre: «Luna», «Tu inicial: A») para un uso futuro sin nombre al lado. Lleva `data-avatar` con lo dibujado (clave o `initial`): no lo usa la interfaz, sirve a los tests para comprobarlo sobre un elemento localizado por su rol.
- *Selector* (`components/profile/AvatarForm.tsx`): `fieldset` + `legend` «Elige tu icono» con 13 `<input type="radio">` nativos («Tu inicial» y los 12), ocultos a la vista (`sr-only`) pero no al teclado ni al lector: el navegador ya da el patrón completo (Tab entra por la opción marcada, las flechas cambian y marcan, se anuncia «Gato, botón de opción, marcado, 4 de 13»). Al abrirse, el foco va a la opción marcada. La marcada no se distingue solo por el color: borde de acento, fondo propio, marca ✓ y nombre en negrita; el foco se dibuja en la etiqueta con `has-focus-visible:` (mismo contorno que `focus-ring`). Rejilla `repeat(auto-fill, minmax(4.25rem, 1fr))`: 4 columnas a 375 px, 3 a 320 px y más cuanto más ancho, sin desbordar. Debajo, una vista previa al tamaño de la cabecera («Vista previa: Gato») y «Guardar icono» / «Cancelar».
- *Guardar:* si lo marcado es lo que ya se ve, se cierra sin petición. Con una clave guardada que esta versión de la interfaz no conoce, lo que se ve (y lo que viene marcado) es «Tu inicial»: guardar sin tocar nada tampoco envía nada, para no borrar en el servidor una clave que quizá conozca otra versión ni avisar de un cambio que no se ve (lo prueba `AvatarForm.test.tsx`). Si no, `PATCH` con `{ avatar: "cat" }` o `{ avatar: null }`; con el 200, `updateUser` (como el nombre) y la barra y la cabecera cambian al instante, sin volver a pedir `/users/me`. Aviso: «Icono de perfil cambiado a «Gato».» o «Icono de perfil cambiado: ahora se muestra tu inicial.» (sale de la respuesta, no de lo marcado). El 400 con `validationErrors.avatar` («Elige uno de los avatares disponibles») va junto al grupo (`role="alert"`, como descripción de la opción marcada, con el foco en ella); red, 429 (`Retry-After`) y 5xx, en el aviso del formulario, que sigue abierto. Los textos son los mismos para `USER` y `ADMIN`.

**Lock de sesión.** El cambio de contraseña y el logout global cambian las cookies, así que `apiFetch` los mete en el mismo Web Lock que login, logout y refresh (`SESSION_ROTATING_PATHS` en `lib/api.ts`): si un refresh con el token viejo respondiera después, su `Set-Cookie` de borrado se llevaría las cookies nuevas. A diferencia del login, un 401 suyo sí se renueva: el lock solo abarca cada envío, se suelta para renovar y la repetición vuelve a cogerlo.

**Seis fuentes, cada una con sus tres estados.** El usuario (cargando, error con «Reintentar» → `refreshUser`), la lista (cargando, error con «Reintentar» → `reload`), los géneros favoritos, los «Me gusta», las cifras de lo visto y «Vistos recientemente» (estas cuatro, dentro de su sección o su franja). Si la lista falla, la cuenta sigue visible y el error aparece solo dentro de la tarjeta «Géneros de tu lista» (`ErrorState` con la prop `compact`, que no reserva media pantalla).

**Estados vacíos (ver 20.9).** Con la lista vacía hay un único estado vacío, en «Géneros que más guardas», y «De tu lista» no se pinta para no repetirlo. «Explorar películas» usa `ExploreLink` (extraído de «Mi lista» para compartirlo): solo aparece si `useCatalogPresence` confirma que hay películas visibles. Los textos son verdad para `USER` y `ADMIN`.

**Accesibilidad.** Un solo `<h1>` (mientras carga o si falla, «Mi perfil»; con el usuario cargado, su nombre), secciones con `<h2>`, `<dl>` para los pares etiqueta-valor y el avatar `aria-hidden` (en la cabecera, la fila de «Cuenta», las opciones del selector y el botón del menú, que se sigue llamando «Menú de usuario»). En el menú de usuario, «Mi perfil» es un `NavLink` (marca `aria-current` cuando ya estás en `/perfil`) y va **antes** de «Cerrar sesión»: con el teclado, el primer Tab desde el botón del menú llega a «Mi perfil» y el segundo a «Cerrar sesión» (lo comprueba el E2E de accesibilidad).

**Tests:** `lib/profile.test.ts` (lógica pura), `lib/avatars.test.ts` (las 12 claves del contrato, nombres, colores y que lo desconocido —también `__proto__`— acaba en la inicial), `components/UserAvatar.test.tsx`, `lib/validation.test.ts` (`normalizeUsername`, `validatePasswordChange`), `lib/api.test.ts` (las dos rutas en el lock y el 401 que se renueva), `components/profile/LikedTitlesSection.test.tsx` (estados, vacío por rol, orden, tope y «Mostrar las N», un «Me gusta» que aparece al momento), `pages/ProfilePage.test.tsx` (usuario y administrador, estados, lista vacía y llena, y cada éxito y error del contrato de «Editar perfil» —en el icono: teclado, opción marcada, cuerpo exacto `{avatar}` y `{avatar: null}`, la barra que cambia al guardar, 400 junto al grupo y red/500/429 en el formulario—, incluida la cuenta atrás del 429 y el 500/502 del logout global), casos nuevos en `Navbar.test.tsx` y `App.test.tsx` (la ruta exige sesión) y `e2e/profile.spec.ts` (flujo completo, 320/375 px sin scroll horizontal, cambiar el nombre y verlo en la barra, elegir un icono con el teclado, verlo en la barra y que persista al recargar, la rejilla de iconos sin desbordar a 375 px, cambiar la contraseña y entrar solo con la nueva, y cerrar sesión en todos los dispositivos; en los dos últimos, el refresh token de otra sesión deja de valer).
### 20.10 bis Tus gustos y la bienvenida (`pages/WelcomePage.tsx`, `components/GenrePicker.tsx`, `components/profile/FavoriteGenresSection.tsx`, `hooks/useFavoriteGenres.ts`, `lib/favoriteGenres.ts`)

**El problema que resuelve: el «arranque en frío».** Las recomendaciones del inicio salían solo de los «Me gusta», así que una cuenta nueva no veía ninguna hasta marcar alguno. Ahora el usuario puede elegir de **3 a 5 géneros favoritos** (decisión del autor) y el servidor los usa como base: **cada género elegido pesa como dos «Me gusta»** (decisión del autor; el cálculo es del backend, cap. 14.8–14.9).

**Contrato que usa la interfaz.**

| Petición | Qué hace |
| :--- | :--- |
| `GET /api/users/me` | Añade `genresOnboardingPending: boolean`: `true` solo para un USER que aún no ha contestado ni saltado la pregunta. Un ADMIN, nunca; las cuentas que ya existían, tampoco (decisión del autor: solo ven la tarjeta del inicio). En el tipo `User` es opcional (puede faltar en la respuesta del `PATCH`) y ausente vale `false`. |
| `GET /api/users/me/genres` | Los favoritos, `[{id, name}]`, por nombre. |
| `GET /api/users/me/genres/options` | Los géneros que se pueden elegir: los que tienen algún título visible. |
| `PUT /api/users/me/genres` `{genreIds}` | Sustituye la lista: vacía (= «Ahora no» o «Quitar mis gustos») o de 3 a 5 ids distintos; si no, 400 `VALIDATION_ERROR` en `validationErrors.genreIds`. Responde 200 con la lista guardada y **cualquier `PUT` cierra la pregunta para siempre**. |
| `GET /api/users/me/recommendations` | `basis` en lugar de `basedOnLikes` (20.1). |

**La pregunta de bienvenida (`/bienvenida`).** Página protegida (tras `RequireAuth`) pero **fuera de `AppShell`**, sin barra, como el login: es un paso y sus dos salidas son sus dos botones. Textos: «Hola, {nombre}», el `<h1>` «Cuéntanos qué te gusta» (recibe el foco al llegar) y «Elige entre 3 y 5 géneros y te recomendaremos películas y series desde el primer día. Podrás cambiarlos cuando quieras en tu perfil.». Si no hay géneros suficientes, el `<h1>` pasa a ser «Te damos la bienvenida» y desaparece la entradilla: pedir que se elija algo imposible se contradecía con el recuadro «Todavía no hay géneros que elegir». Debajo, el selector (`GenrePicker`, grupo «Tus géneros favoritos»), **«Guardar»** (con `aria-disabled` y no `disabled` mientras no haya de 3 a 5: sigue en el orden del teclado y tiene el contador como descripción) y **«Ahora no»**, siempre visible, con la explicación «Con «Ahora no» no volveremos a preguntártelo; podrás elegirlos en tu perfil.» (es verdad: el `PUT []` la cierra). Al terminar, aviso («Hemos guardado tus gustos. Puedes cambiarlos cuando quieras en tu perfil.» o «De acuerdo. Puedes elegir tus géneros cuando quieras en tu perfil, en «Tus gustos».») y `<Navigate replace>` al destino guardado («Atrás» no vuelve a la pregunta).

Casos sin callejón sin salida:
- **Con menos de 3 géneros elegibles** (`hasEnoughGenreOptions`; revisión de `qa`): el mínimo es imposible, así que no se pinta el selector (antes, con 1 o 2, salía un «Guardar» que nunca se habilitaba y un contador que pedía «Elige al menos 1 más» sin que quedara ninguno). Solo **«Continuar»** (también `PUT []`), **sin aviso** al terminar («Puedes elegir tus géneros cuando quieras» sería falso; la página ya lo explicó). Textos (`genreShortageTitle`/`genreShortageMessage`/`GENRE_SHORTAGE_LIKES_HINT`), que hablan de títulos **visibles** porque un ADMIN puede tener series con género pero sin episodios y «no hay títulos con género» sería falso para él:
  - ninguno: «Todavía no hay géneros que elegir» + «Ningún título visible tiene género todavía. Cuando haya títulos de al menos 3 géneros, podrás elegir tus favoritos en tu perfil, en «Tus gustos».»;
  - 1 o 2: «Todavía no hay géneros suficientes» + «Hacen falta títulos visibles de al menos 3 géneros y por ahora solo los hay de «Acción» y «Comedia». Cuando haya títulos de al menos 3 géneros, podrás elegir tus favoritos en tu perfil, en «Tus gustos». Mientras tanto, los títulos que marques con «Me gusta» también sirven para recomendarte otros parecidos.» (lo de los «Me gusta» no se dice sin ningún género con títulos: no habría nada que recomendar).
- Si no cargan los géneros: `ErrorState` con «Reintentar», y «Ahora no» sigue ahí.
- Si el `PUT` falla (red, 5xx, 429): aviso, reintento con el mismo botón y **«Continuar sin guardar»** («te lo volveremos a preguntar la próxima vez que entres»: el servidor no la cerró, así que solo se cierra en esta visita).
- Un 400 de `genreIds` (p. ej. un género se quedó sin títulos mientras se elegía) va junto al grupo, con el foco en él, y se vuelven a pedir las opciones. La selección solo cuenta y envía las que siguen ofreciéndose (`visibleSelected`, como el editor del perfil): si no, la casilla del rechazado desaparecía pero seguía contando («3 de 5. Ya puedes guardar» con 2 a la vista) y cada «Guardar» lo reenviaba.
- Quien entra en `/bienvenida` sin tenerla pendiente vuelve al inicio sin aviso (y no se piden las opciones).

**La redirección, una sola vez: en `RequireAuth`.** Si el usuario de la sesión cumple `needsGenresOnboarding` (USER con `genresOnboardingPending === true`), cualquier ruta protegida le lleva a `/bienvenida` con `state.from` = la ruta completa (con búsqueda y fragmento). Se eligió la guarda porque es el único sitio por el que pasan los dos momentos que piden la pregunta —tras el login (`RedirectIfAuthenticated` manda a `/`, que pasa por `RequireAuth`) y al cargar la app con sesión— y porque así nunca alcanza las páginas públicas (`/verificar-email`, `/recuperar-contrasena`, `/restablecer-contrasena`), que no van dentro de ella. «Una sola vez» lo garantiza el estado: tras guardar o saltar, `useSaveFavoriteGenres` pone `genresOnboardingPending: false` en la sesión con `updateUser` (el servidor ya la cerró; volver a pedir `/users/me` pasaría por «cargando» y haría parpadear las guardas). Lo hace con el **actualizador funcional** de `updateUser` (`updateUser((latest) => …)`, que recibe el usuario más reciente guardado en `AuthContext`), igual que «Continuar sin guardar»: con `{ ...user, … }` y el `user` de un render anterior, un nombre o un avatar cambiados mientras el `PUT` estaba en vuelo volvían a su valor anterior (observación de `security`; pasa de verdad si el componente que guardó ya se desmontó, porque TanStack termina la mutación con las últimas opciones que vio; lo prueba `hooks/useFavoriteGenres.test.tsx`). `welcomeDestination` valida el destino: solo rutas internas que empiezan por una única `/` y nunca la propia `/bienvenida`.

**El selector común (`GenrePicker`).** El mismo en la bienvenida y en el perfil. `fieldset` + `legend` y un `<input type="checkbox">` nativo por género, oculto a la vista (`sr-only`) pero no al teclado ni al lector (mismo patrón que `AvatarForm`): lo marcado lleva borde de acento, fondo, ✓ y negrita, y el foco se dibuja en la etiqueta. El contador («Has elegido N de 5.» + «Elige al menos N más.» / «Ya puedes guardar.» / «Es el máximo: quita uno si quieres elegir otro.», `genreCounterMessage`) es una región `role="status"` que siempre existe y es la descripción del grupo. **Al llegar a 5**, las casillas sin marcar llevan `aria-disabled` (no `disabled`, que las sacaría del teclado y del lector sin explicar por qué), tienen el contador como descripción y no se marcan. Rejilla de 2 columnas a 375 px hasta 5 en `xl`: aprovecha el ancho.

**«Tus gustos» en el perfil (`FavoriteGenresSection`).** Para USER y ADMIN (decisión del autor). `section#tus-gustos` con su `<h2>`. Estados: «Cargando tus gustos...», error compacto con «Reintentar», vacío («Aún no has elegido tus géneros favoritos» + «Elige entre 3 y 5 y te recomendaremos en el inicio películas y series de esos géneros, junto con las parecidas a lo que marques con «Me gusta».» + «Elegir géneros») y lista (etiquetas + «Los tenemos en cuenta para recomendarte películas y series en el inicio, junto con lo que marcas con «Me gusta».» + «Editar» y «Quitar mis gustos»). «Editar» abre el editor en la misma sección (grupo «Elige entre 3 y 5 géneros», «Guardar» y «Cancelar»; al cerrarse, el foco vuelve al botón que lo abrió; con menos de 3 géneros elegibles no hay selector ni «Guardar»: los mismos títulos y explicaciones que en la bienvenida, sin la frase de cuándo elegirlos —ya se está en el perfil—, y solo «Cancelar»); marca los favoritos que **siguen** siendo elegibles y avisa si alguno ya no tiene títulos («… ya no tiene títulos, así que no se puede elegir: si guardas, dejará de estar entre tus gustos.»). «Quitar mis gustos» pide confirmación (`ConfirmDialog` «¿Quitar tus gustos?»: «Dejaremos de usar estos géneros para recomendarte títulos. Podrás volver a elegirlos cuando quieras.»); el error sale dentro del diálogo y, al terminar, el foco va al `<h2>`. Al llegar con `#tus-gustos` (la tarjeta del inicio), el foco va al `<h2>` (después del de `RouteChangeFocus`), lo que lleva la página hasta la sección sin quedar bajo la barra (`scroll-margin-top`).

**Caché.** Raíz propia `favoriteGenres` (`lib/queryKeys.ts`): `mine` (favoritos, dato personal) y `options`. Tras un `PUT`, la respuesta sustituye a `mine` sin volver a pedirla, las recomendaciones se **descartan** (`resetQueries`, como tras un «Me gusta») y `options` no se toca (no depende de lo elegido). `keysAffectedBy` invalida las dos tras cualquier cambio del catálogo (un género renombrado o borrado, o un título que hace elegible o no un género). Todo se vacía en cada cambio de sesión.

**Tests:** `lib/favoriteGenres.test.ts` (límites, contador, `recommendationsReason` por `basis`, a quién se pregunta, destino seguro), `pages/WelcomePage.test.tsx` (redirección con destino y foco; ADMIN y cuentas sin la pregunta; 3–5 y el contador; el máximo con `aria-disabled`; «Ahora no»; sin géneros y con 1 o 2; errores de carga, de guardado —con «Continuar sin guardar»— y 400, que deja de contar el rechazado; recomendaciones descartadas), `hooks/useFavoriteGenres.test.tsx` (cerrar la pregunta no deshace un cambio de nombre), `context/AuthContext.test.tsx` (`updateUser` funcional), `components/profile/FavoriteGenresSection.test.tsx` (ver, editar, cancelar, quitar, errores, favorito sin títulos, menos de 3 elegibles, foco con `#tus-gustos`, USER y ADMIN), `components/RecommendedRows.test.tsx` (la tarjeta no sale con menos de 3 elegibles ni si fallan), `pages/HomePage.test.tsx`, `App.test.tsx` (tras el login se llega a `/bienvenida`; las páginas públicas no desvían) y `e2e/favorite-genres.spec.ts` (cuenta nueva → login → elige 3 → recomendaciones sin «Me gusta»; «Ahora no» → destino, tarjeta y no vuelve a preguntar; perfil: elegir, cancelar, quitar; ADMIN sin pregunta pero con sección; públicas sin desvío), más `/bienvenida` y el editor en `accessibility.spec.ts` y `responsive.spec.ts`.

**Los E2E y la pregunta.** Toda cuenta nueva la tiene pendiente, así que `createUserWithToken` (el fixture `user`) la cierra por API con `PUT []` salvo con `{ genresOnboarding: 'pending' }`, y los specs que registran a mano y entran con el formulario usan `skipGenresQuestionIfAsked` (`e2e/support/fixtures.ts`), que pulsa «Ahora no» si aparece. No se cerró en `registerVerifiedUser` porque exigiría un login por API, y un login correcto convierte la IP en «conocida» (cap. 11.2), lo que cambiaría los tests del bloqueo de cuenta.

---

## 21. Frontend: accesibilidad, estilos e imágenes

### 21.1 Accesibilidad

- `lang="es"` y un `<title>` por página (`useDocumentTitle`).
- **Enlace «Saltar al contenido»** (`SkipLink`): el primer `Tab` lo muestra y lleva directamente al contenido, sin recorrer la barra.
- Estructura semántica: `<header>`, `<nav>`, `<main>`, un solo `<h1>` por página.
- Foco siempre visible (utilidad `focus-ring`); botones de solo icono con `aria-label`.
- Buscador con el patrón *combobox* (`role="combobox"`, `listbox`, `aria-activedescendant`) y una región `aria-live` que anuncia el número de resultados.
- Avisos en regiones `aria-live` que **existen desde el principio** (los lectores de pantalla solo anuncian cambios en regiones que ya estaban).
- `prefers-reduced-motion`: si el sistema pide menos movimiento, se quita lo que mueve (desplazamientos, escalas, giros, pulsos) pero se conservan los fundidos de opacidad (ver «Entrada con movimiento» en este capítulo).
- Contrastes calculados para cumplir WCAG AA (4,5:1); las cifras están comentadas en `index.css`.
- **Botones que trabajan sin soltar el foco** (revisión del frontend del 2026-11-17, E-1/E-2). Un botón con `disabled` pierde el foco si lo tenía (el navegador lo manda a `<body>`): quien usaba el teclado volvía al principio de la página cada vez que guardaba en «Mi lista» o enviaba un formulario. `components/Button.tsx` tiene las props `pending` (`aria-disabled` + `aria-busy`, mientras se procesa) e `inactive` (solo `aria-disabled`); las dos anulan el clic, así que tampoco hay envíos dobles con Intro. Las usan «Mi lista», «Me gusta», todos los botones de envío, los reenvíos, `ConfirmDialog`, `LoadMoreFooter` y el logout del perfil; `disabled` solo queda en los «Cancelar», que no tienen el foco mientras se guarda. Tras un error del servidor que no es de un campo (p. ej. un 401 en el login), **el foco va al aviso** (decisión del autor, 2026-11-18): `FormAlert` es por defecto un grupo enfocable (`tabIndex={-1}`, nombrado por su texto, con `focus-ring`) **sin** región viva, para que el lector lo lea una sola vez al recibir el foco; desde ahí, Tab lleva al primer campo. Si el mismo envío marca campos con error, el foco va al primer campo con error y el aviso usa `takeFocus={false}` (entonces sí es `role="alert"`); `pages/admin/formErrors.ts` (`hasFieldErrors`) decide el modo en registro, restablecer, cambiar la contraseña y los formularios del panel. El modo se fija al aparecer cada mensaje: corregir un campo no le quita el foco a quien escribe. `src/test/buttonState.ts` comprueba `aria-disabled` y que no haya `disabled`.
- **Un solo anuncio de errores** (M2/B1). Los errores de cada campo ya **no** son regiones vivas (`role="alert"` en cada uno hacía que el lector se interrumpiera a sí mismo): se asocian al campo con `aria-describedby`, y `aria-invalid` vale siempre `"true"` o `"false"` (sin valor, Firefox y Safari podían anunciar «no válido» antes de escribir). Se anuncia el resumen (`FormAlert`) o se lleva el foco al primer campo con error. El único error que aparece sin enviar (el año de los filtros) va a una región `status` cortés con medio segundo de retraso (`hooks/useDelayedAnnouncement.ts`).
- **`dialog[open]` acaba en `scale: none`, no en `scale: 1`** (revisión B11): cualquier `scale` distinto de `none` hace del `<dialog>` el bloque contenedor de sus hijos `position: fixed`, y como el diálogo es el que se desplaza, la zona de avisos de dentro se movía con el contenido. La entrada sigue animándose desde 0.96.
- **Diálogos con formulario** (E-4): `Modal` pasa el motivo del cierre (`ModalCloseReason`: `'escape' | 'backdrop' | 'forced'`). En `pages/admin/EpisodeFormDialog.tsx`, con cambios sin guardar, Escape o un clic fuera muestran «Tienes cambios sin guardar…» con el foco en «Seguir editando»; un segundo Escape descarta, porque los navegadores no dejan anular dos Escape seguidos (el aviso lo explica, y en pantallas táctiles se oculta).
- **Tráiler** (E-3): el reproductor de YouTube se quedaba con el foco al cargar y Escape no cerraba, aunque el pie diga «Pulsa Esc para cerrar». `useFocusStealGuard` (en `TrailerDialog.tsx`) devuelve el foco a «Cerrar el tráiler» cuando el reproductor se lo queda solo al cargar; si es el usuario quien entra en el vídeo (con Tab o con un clic pasado 1 s), se respeta. Desde Chromium 158 el `sandbox` del `<iframe>` ya impide que un marco de otro origen se enfoque sin activación de usuario, pero el guardia sigue haciendo falta en otros navegadores y versiones; el E2E (`keyboard-focus.spec.ts`) le da esa activación al reproductor simulado a propósito para poder seguir probándolo.
- **Móvil** (M1 y E-11): los controles de formulario miden 16 px (`text-base sm:text-sm`): con menos, iOS Safari amplía la página al tocarlos. Las zonas táctiles miden al menos **44×44** (buscador, icono «Administrar» de la barra, chips de género de la ficha, además de lo que ya llegaba).
- **Avisos** (revisión B4/B5/E-10, `context/ToastContext.tsx`, `ToastViewport`): los de **error no se cierran solos** (los demás sí); un aviso idéntico sustituye al anterior en vez de apilarse, y también uno con la misma **clave** (`{ key }` en `success`/`error`/`info`; `errorFrom` la pone sola a los 429 con `rateLimitToastKey`: todos los de escrituras personales comparten una, porque el servidor tiene un único contador, y el del refresh otra). La sustitución es **en el sitio** (`enqueue`): conserva el nodo y su «Cerrar aviso», así que el foco no se pierde; solo se vuelve a montar el párrafo (`key={version}`), que la región viva anuncia una vez. El tope de 4 descarta el que lleva más tiempo sin cambiar (11.5; antes, pulsar el corazón cuatro veces durante la espera dejaba cuatro avisos fijos con esperas distintas); la zona es una `<section aria-label="Avisos">` con las dos regiones vivas dentro; al cerrar con el teclado un aviso que tenía el foco, este va al siguiente aviso, si no al elemento anterior y, si ya no existe, al `<main>`. En móvil van **justo debajo de la barra** (`top: calc(var(--navbar-height) + .75rem)`): abajo tapaban botones como «Cambiar» de la contraseña, y encima de la barra un error persistente la tapaba entera. Cuando la barra se aparta al bajar, los avisos suben con ella (`Navbar` marca `data-navbar-away` y la variante `navbar-away` de `index.css` usa la misma condición) y la zona publica su altura en `--toasts-height`, que se suma al `scroll-margin-top` para que el foco no quede debajo. En `sm` y más, abajo a la derecha. **Un aviso provocado desde un diálogo espera a que se cierre** (`hooks/useToastAfterDialog.ts`): si naciera dentro, se pintaría en el diálogo y se recrearía en la página, y podría leerse dos veces.
- **Sin saltos de maquetación** (D-11): `components/StableLabel.tsx` apila las dos etiquetas de un botón que cambia de texto («Mi lista»/«En mi lista», «Me gusta»/«Te gusta») en la misma celda, así que el botón mide siempre lo mismo (solo se anuncia la visible); `FormField messageSlotClassName` reserva la línea del error del año en los filtros. El inicio muestra el error **por bloque** (`components/RowError.tsx`, D-10): si solo fallan las películas, las series y las recomendaciones se siguen viendo.
- **Autocompletado** (A1): el login es por correo, así que el email lleva `type="email"` y `autocomplete="username"` (lo que reconocen los gestores de contraseñas como identificador) y el nombre de usuario `nickname`, sin mayúsculas ni corrector. Antes el registro marcaba el nombre como `username`: el gestor lo guardaba como identificador y lo rellenaba en el campo de correo del login, que fallaba y contaba como intento para el bloqueo. Las contraseñas usan `current-password`/`new-password` (y el cambio de contraseña lleva un campo `username` oculto para que el gestor la asocie a la cuenta).
- **Un 429 en una acción dice qué no se hizo** (límite de escrituras personales, 11.5). `toast.errorFrom(error, fallback)` y `actionErrorMessage` componen «qué no se hizo» + «Has hecho demasiados cambios en poco tiempo: espera N y vuelve a intentarlo». El texto es fijo, sin cuenta atrás, para que la región viva no lo vuelva a leer. Sin el contexto, el aviso «Demasiados intentos» no decía qué se había perdido.
- **El foco nunca queda tapado por la barra fija** (WCAG 2.2 · 2.4.11): variable `--navbar-height` y `scroll-margin-top` en el contenido (detalle en 20.7).
- **El foco no se pierde al pulsar «Reintentar»** (WCAG 2.4.3; `hooks/useRetryFocus.ts`, usado por `ErrorState`, por el «Reintentar» de los géneros de `GenreCheckboxes` y por el de la barra de filtros). Al reintentar, el aviso de error deja paso a la silueta de carga y el botón pulsado desaparece del DOM: el foco caía en `<body>` y quien usa teclado o lector de pantalla perdía su sitio (el siguiente `Tab` empezaba desde arriba). Ahora:
  1. Cuando el botón pulsado desaparece, el foco va a un **elemento estable de la misma zona**: el que se indique (`ErrorState retryFocusRef`, o el `getTarget` del hook) o, si no, el **antecesor más cercano enfocable por código** (`tabIndex={-1}`) que siga en la página; en último término, el `<main id="contenido">`. Destinos actuales: el `<h2>` «Resultados» de los listados con filtros (`FilteredCatalogResults`), el `<h1>` «Mi lista», el `<h2>` de cada listado del panel (el mismo que recibe el foco tras borrar), el contenedor de «Películas similares» en `MovieDetailPage` y el de la tarjeta «Géneros de tu lista» del perfil (los dos con `tabIndex={-1}`, `focus-ring` y presentes en todos los estados), el grupo «Géneros» de los formularios del panel (`fieldset` con `tabIndex={-1}`) y el desplegable «Género» de la barra de filtros. Las páginas cuyo error es la página entera (portada, `/peliculas`, `/series`, detalle, formularios, guardas de ruta) usan el `<main>`.
  2. Si el reintento **vuelve a fallar**, el nuevo «Reintentar» de esa zona recoge el foco (el destino del paso 1 queda "aparcado" en una variable del módulo hasta que el foco sale de él).
  3. **Nunca roba el foco:** los dos pasos solo actúan si el foco sigue en `<body>` o en ese destino; si el usuario se ha ido a otro sitio (o el cambio de página ya lo llevó al contenido), no se toca.
  
  Se hace con la `ref` de callback del botón (React 19 llama a su limpieza cuando el botón sale del DOM, se desmonte el aviso entero o solo el botón) y una microtarea, porque en ese instante el botón aún está en el documento. El foco se mueve con `preventScroll`. Límite conocido: si el reintento termina en «sin resultados» y el destino desaparece con ellos (la fila de similares vacía se oculta), el foco vuelve a caer en `<body>`. Tests: `components/ErrorState.test.tsx` (zona propia, `retryFocusRef`, `<main>`, nuevo fallo, sin robar el foco) y aserciones de foco en `SimilarMoviesRow`, `RouteGuards`, `MoviesPage` (resultados y géneros), `MyListPage`, `ProfilePage`, `AdminMoviesPage` y `MovieFormPage`; todos fallan sin el arreglo.
- **El contorno de los controles también cuenta** (WCAG 1.4.11 pide 3:1 en los elementos de interfaz). El borde de los campos era `white/15` (1,47:1) y pasó al token `field-border` (`#687286`: 3,90:1 sobre `canvas` y 3,55:1 sobre `surface`). El contorno del buscador de la barra (`SearchBar`) también usa `field-border` (3,91:1 sobre `canvas` por fuera y 3,33:1 sobre `surface-raised` por dentro). Queda pendiente de decisión del autor el borde `white/30` de los botones `outline` y de las temporadas inactivas de `SeasonPicker` (≈2,7:1; llevan texto, así que el borde no es lo único que los identifica).
- La barra ya no tiene secciones reservadas: «Películas» (`/peliculas`) y «Series» (`/series`) son `NavLink` sin `end`, así que siguen marcadas en sus subrutas y con filtros en la URL. La constante `PLANNED_SECTIONS` (texto atenuado, no enfocable y con «(próximamente)») se retiró al crear la página de películas.

### 21.2 Estilos (Tailwind CSS v4)

Tailwind genera clases de utilidad (`flex`, `p-4`, `text-sm`…) y solo incluye en el CSS final las que se usan. En la versión 4 se configura **en CSS**, no en un `tailwind.config.js`:

```css
@theme {
  --color-canvas: #0e1117;   /* fondo */
  --color-accent: #e8a020;   /* color de marca */
  ...
}
```

Cada token genera sus clases (`bg-canvas`, `text-accent`…). Regla del proyecto: **cero `style={{...}}`**, todo con clases y tokens; si cambias un color, cambia en un solo sitio. `postcss.config.js` solo carga el plugin de Tailwind para Vite.

**Botones (`components/buttonStyles.ts`).** Hay cinco variantes con jerarquía: `primary` (acento), `light` (acción principal sobre imágenes), `outline` (secundaria), `ghost` (terciaria, sin borde: pesa menos y no compite con las otras) y `danger`. Todos se hunden un 3 % al pulsar (`active:scale-97`, 150 ms, curva `ease-out-strong`), salvo los desactivados y con movimiento reducido: es la confirmación física de que el clic se ha registrado. `WatchButton` y `FavoriteButton` aceptan `className` para colocarlos en una rejilla.

**Detalles globales en `index.css`:** el texto seleccionado y el cursor de los campos usan el acento (la selección da 9,33:1), y la barra de desplazamiento usa la paleta oscura en vez de la del sistema.

### 21.3 Imágenes (`components/MoviePoster.tsx`)

- La imagen sale **siempre de `movie.imageUrl`** (lo que diga la base de datos). La vista previa del formulario del panel también: usa un objeto película «borrador» con la URL que se está escribiendo.
- `loading="lazy"`: solo se descarga al acercarse a la pantalla. La del banner, en cambio, carga con prioridad alta, porque es lo primero que se ve.
- Ancho y alto reservados: la página no «salta» al cargar.
- Si no hay URL o la imagen falla, se muestra un hueco con icono y título, hecho con HTML (no es otra imagen, así que no puede fallar en bucle). El hueco lleva **un degradado elegido por el título** (`lib/posterFallback.ts`): un hash del título (FNV-1a) escoge uno de 6 degradados, así que la misma película tiene siempre el mismo color y varios huecos seguidos no parecen una página sin cargar. Todos los degradados dan un contraste de 9:1 o más con el texto blanco (cifras en el código).
- **Banner y modal: fondo desenfocado + póster entero.** Las portadas son verticales (2:3) y el banner y la cabecera del modal son horizontales. Con `object-cover`, una imagen vertical en una caja horizontal solo deja ver una franja central ampliada (antes se veía un «PARTE DOS» gigante y borroso). Por eso el banner usa la misma imagen dos veces: como **fondo** a sangre, muy desenfocado y bajo un velo `canvas/60` (con degradados hacia el color de fondo) para que el texto se lea, y como **póster nítido entero** pegado al título, en todos los anchos. El modal hace lo mismo. Ambas usan la misma URL, así que el navegador la descarga una sola vez. La versión de fondo se pinta con la prop `backdrop` de `MoviePoster` (sin icono ni título si falla, y oculta a los lectores de pantalla porque es decorativa). Los E2E vigilan tres cosas: que el fondo cubre su sección, que el póster se ve entero, en proporción 2:3 y sin recortar (`e2e/support/images.ts`), y que entre póster y título no hay más de 64 px (`e2e/responsive.spec.ts`).
- **Por qué el póster va junto al título (revisión de diseño del 2026-10-03).** Antes, a 1280 px, el póster estaba en el borde derecho, a ~430 px del texto: por proximidad se leían como dos cosas sin relación. En móvil iba detrás del texto y el degradado tapaba su mitad, así que parecía una imagen rota. Ahora en móvil es una rejilla de dos columnas (póster pequeño | título) con metadatos, sinopsis y botones a todo el ancho debajo. La columna de texto usa `display: contents` en móvil (sus hijos se colocan directamente en la rejilla) y desde `md` pasa a ser una columna flex junto al póster; así no hay que duplicar el marcado para cada tamaño.
- **El velo del 60 %** se eligió calculando el peor caso (fondo blanco puro detrás): título 7,5:1, sinopsis 6,0:1 y etiquetas de género 4,8:1. Con un 55 % los géneros bajaban a 4,3:1 y no llegaban a WCAG AA. Las cifras están en `HeroBanner.tsx`.
- `referrerPolicy="no-referrer"`: si la imagen está en un servidor ajeno, ese servidor no recibe la URL de la aplicación de cada visitante.
- Las portadas de ejemplo están en `public/covers/*.webp` (se sirven como `/covers/...`). El script opcional `docs/portadas-locales.sql` apunta las películas de ejemplo a ellas. Las 30 películas y series añadidas el 2026-10-16 apuntan a `/covers/<slug>.webp`; mientras no exista el archivo, `MoviePoster` muestra el respaldo con el título (la lista de archivos que faltan está en el plan, 2.4).

### 21.4 «Ver ahora» y «Ver tráiler»

**Vídeo y tráiler son dos campos distintos y opcionales** (migración `V6`, sección 5.4): `videoUrl` es el contenido (película o episodio) y `trailerUrl` el avance de YouTube (película o serie; los episodios no tienen). El motivo fue un texto que mentía: con el tráiler guardado como vídeo, «Ver ahora», «Empezar a ver» y el «Ver» de cada episodio abrían un tráiler. Regla: **ningún botón dice «Ver» si no hay un vídeo de verdad**.

**«Ver ahora» / «Empezar a ver» (o «Ver T2:E3», 15 bis.5) / «Ver»** (`components/WatchButton.tsx`):

- Abre `videoUrl` en una pestaña nueva **solo si es una URL `http`/`https` válida y sin credenciales** (`lib/utils.ts` → `getSafeVideoUrl`). Así una URL maliciosa como `javascript:...` nunca se ejecuta. Lleva `rel="noopener noreferrer"` para que la página nueva no pueda controlar la nuestra.
- **Sin vídeo (o con una URL insegura) no pinta nada.** Antes enseñaba un botón desactivado con el motivo; con el catálogo entero sin vídeos, la aplicación se llenaría de botones que prometen algo que no existe. Quien decide la jerarquía de las demás acciones usa la misma condición (`getSafeVideoUrl(videoUrl) !== null`).

**«Ver tráiler»** (`components/TrailerButton.tsx` + `components/TrailerDialog.tsx` + `lib/youtube.ts`):

- **Dónde:** banner de la portada y de `/peliculas` (`HeroBanner`), banner de `/series` (`SeriesHeroBanner`) y páginas `/peliculas/:id` y `/series/:id`, solo si hay un tráiler válido. Principal (`light`) cuando no hay «Ver ahora»/«Empezar a ver»; secundaria (`outline`) cuando lo hay (en el banner de `/series` siempre secundaria: la principal es «Más información»). Icono de claqueta, distinto del triángulo de reproducir. Es un **botón** (abre un diálogo, no navega) con `aria-haspopup="dialog"` y nombre accesible «Ver tráiler de Dune» (`aria-label`, que empieza por el texto visible).
- **Validación** (`lib/youtube.ts`, gemela de `@YouTubeUrl` del backend, con sus mensajes: «El tráiler debe ser un enlace de un vídeo de YouTube» y «La URL del tráiler no puede superar los 500 caracteres»). Formas aceptadas, siempre `https://` en minúsculas, sin credenciales, sin puerto, sin fragmento y solo ASCII visible: `https://(www.|m.|)youtube.com/watch?v=<id>` (con **un solo** `v`; otros parámetros se ignoran), `https://youtu.be/<id>` (parámetros opcionales), `https://www.youtube.com/embed/<id>` y `https://www.youtube-nocookie.com/embed/<id>`; id = `[A-Za-z0-9_-]{11}`. Son expresiones ancladas de principio a fin: tras el host viene obligatoriamente `/`, así que `youtube.com.evil.com`, `youtube.com:443` o `usuario@youtube.com` no encajan. `normalizeYouTubeUrl` devuelve la forma normalizada `https://www.youtube.com/watch?v=<id>`, la única que guarda el servidor (la exige también un `CHECK` de la base). **Los parámetros (`?…`) siguen el criterio de `java.net.URI`** del backend (`QUERY_CHAR`): ni `#`, ni espacios o controles, ni no ASCII, ni `< > " { } | ^`, acento grave o barra invertida; un `%` solo seguido de dos hexadecimales (`%20` sí; `%`, `%4`, `%zz` no), y los corchetes `[ ]` sí (`a[]=1`). Antes el cliente aceptaba un `%` mal formado y rechazaba los corchetes (incidencia QA trailer-1): el formulario daba por bueno un enlace que el servidor rechazaba con 400, o al revés. **La paridad la vigila un catálogo común**, `frontend/src/test/youtubeTrailerUrlCases.json` (url → normalizada, «formato» o «longitud»), que leen `lib/youtube.parity.test.ts` y el `YouTubeUrlParityContractTest` del backend: si se cambia la validación de un lado, falla la suite del otro. Ya no tiene excepciones toleradas.
- **El `<iframe>` nunca recibe el texto de la API.** `getTrailer` (y `getYouTubeEmbedUrl`) solo aceptan la forma **normalizada**, sacan el id con una expresión anclada, lo revalidan y construyen desde cero `https://www.youtube-nocookie.com/embed/<id>?autoplay=1&rel=0`. Si el valor no es esa forma exacta, no hay botón. `youtube-nocookie.com` es el modo de privacidad mejorada (sin cookies de seguimiento hasta reproducir) y el único origen que abre la CSP (`frame-src`, capítulo 4); `autoplay=1` porque ya se ha pulsado «Ver tráiler»; `rel=0` para que al acabar solo sugiera vídeos del mismo canal.
- **Diálogo** (`TrailerDialog`, sobre `Modal`): título «Tráiler de <título>», foco inicial en «Cerrar el tráiler», reproductor 16:9 con `aspect-video` (en un móvil apaisado se limita también por el alto, `max-w-[calc((100dvh-10rem)*16/9)]`, para verse entero) y debajo «Ver en YouTube» (pestaña nueva, `noopener noreferrer`, al enlace normalizado). Atributos del `<iframe>`: `title`, `loading="lazy"`, `referrerPolicy="strict-origin-when-cross-origin"` (YouTube solo recibe el origen), `allow="autoplay; encrypted-media; picture-in-picture; fullscreen"` (lo mismo que permite la `Permissions-Policy`), `allowFullScreen` y `sandbox="allow-scripts allow-same-origin allow-presentation allow-popups allow-popups-to-escape-sandbox"` (lo mínimo para que el reproductor funcione y para que la pestaña de youtube.com que abre su logotipo no herede el sandbox; sin `allow-top-navigation`, el marco no puede sacar al usuario de StreamBox).
- **Teclado dentro del reproductor: limitación conocida** (incidencia QA trailer-2). Escape cierra el diálogo solo mientras el foco está en StreamBox. Cuando entra en el `<iframe>` (con Tab o al hacer clic en el vídeo), las teclas las recibe el documento de YouTube, que es de **otro origen**, y el navegador no deja que la página las vea ni las capture: es una barrera de seguridad, no un fallo que se pueda arreglar aquí. Mayús+Tab sí saca el foco del marco (vuelve a «Cerrar el tráiler») y entonces Escape cierra. Por eso el diálogo enseña, junto a «Ver en YouTube», la pista «Pulsa Esc para cerrar. Si estás dentro del vídeo, sal antes con Mayús+Tab.» (`text-xs text-muted`, 5,5:1 sobre `surface`). Dice «sal antes» y no «pulsa una vez» porque el reproductor real puede tener varios controles detrás. Se oculta en pantallas táctiles (`pointer-coarse:hidden`): allí nadie pulsa Esc y se cierra con el botón o tocando el fondo. Lo prueba `e2e/trailer-keyboard.spec.ts` con un reproductor de otro origen simulado (`page.route`): Tab entra, Mayús+Tab vuelve a «Cerrar», Escape cierra y el foco vuelve a «Ver tráiler»; comprobado también a mano con el reproductor real de YouTube en Chromium.
- **Cerrar** (Escape, botón o clic en el fondo) **desmonta el diálogo**: desaparece el `<iframe>` y el vídeo se detiene (un `<dialog>` cerrado pero montado seguiría sonando). El foco vuelve a «Ver tráiler» explícitamente (`flushSync` + `focus()`), porque Safari no enfoca un botón al pulsarlo con el ratón y `Modal` devolvería el foco a `<body>`. El diálogo se pinta en un *portal* a `<body>` para no contar como una acción más en la rejilla del banner (20.8 bis).
- **Tests:** `lib/youtube.test.ts` (formas aceptadas y rechazadas, `%` y corchetes en los parámetros, longitud, `getTrailer`), `lib/youtube.parity.test.ts` (el catálogo común con el backend), `components/TrailerButton.test.tsx` (sin tráiler no hay botón, `src` y atributos exactos, título del diálogo, pista de teclado, Escape y «Cerrar» con el foco devuelto, `<iframe>` desmontado, portal), `e2e/trailer-keyboard.spec.ts` (teclado dentro del reproductor), `e2e/trailer-layout.spec.ts` (acciones de 1 a 4 a varios anchos), `WatchButton.test.tsx`, `HeroBanner.test.tsx`, `SeriesHeroBanner.test.tsx`, los de las dos páginas de detalle y de los formularios del panel, y `e2e/trailer.spec.ts` (combinaciones del catálogo sembrado: el banner con vídeo y tráiler, «Tenet» solo con tráiler —sembrado con `youtu.be`, así que prueba la normalización del servidor—, «Noches de Invierno» sin nada, la serie del banner con tráiler y «Estación Polar» con episodios sin vídeo; las peticiones a YouTube se responden con una página vacía).

---

## 22. Tests

### 22.1 Resumen

| Suite | Herramienta | Nº | Comando |
| :--- | :--- | :--- | :--- |
| Backend (H2 + PostgreSQL real) | JUnit 5, Spring Boot Test, MockMvc, Mockito, Testcontainers | 5491 con Docker y sin omitidos (2026-12-28, tras los tests del aviso de jjwt) | `.\mvnw.cmd test` (desde `streambox/`) |
| Backend (solo PostgreSQL real) | Testcontainers | Incluidos en el total anterior | Paquete `postgres`; se omiten si Docker no está en marcha (sin Docker, Maven cuenta cada test parametrizado omitido como uno). Solo ellos: `.\mvnw.cmd test "-Dtest=Postgres*"` |
| Frontend (lógica y componentes) | Vitest, Testing Library | 2613 | `npm run test` (desde `frontend/`) |
| Frontend (flujos completos) | Playwright (Chromium) | 287 (+24 de capturas, que se omiten; ~10 min) | `npm run test:e2e` |

### 22.2 Tests del backend

Están en `streambox/src/test/java/com/emilio/streambox/`. Hay dos estilos:

**Tests de integración** (la mayoría, `*IntegrationTest`):

```java
@SpringBootTest                 // arranca la aplicación completa
@ActiveProfiles("test")         // con application-test.properties (H2)
@AutoConfigureMockMvc           // MockMvc: simula peticiones HTTP sin red real
class FavoritesControllerIntegrationTest { ... }
```

Prueban de verdad todo el recorrido del capítulo 2: filtros, seguridad, controlador, servicio, base de datos y manejador de errores.

- **Perfil `test`**: H2 en memoria en modo PostgreSQL, Flyway aplica las migraciones reales, secreto JWT fijo (no necesitas `JWT_SECRET`) y límites de rate limiting altísimos para que no molesten.
- **Una base H2 por contexto de Spring** (`jdbc:h2:mem:streambox_${random.value}` y `spring.datasource.hikari.max-lifetime=0` en `application-test.properties`). Motivo: un fallo de **H2 2.4.240** liga cada `CHECK … IN (…)` (p. ej. `ck_users_role`) a la **sesión de la conexión que lo creó** (la de Flyway); si esa conexión se cierra, todo `INSERT` en la tabla falla con «Database is already closed». Antes todos los contextos compartían una base: con Docker hay más de 32 contextos, la caché de Spring expulsaba el que la había migrado y **105 tests** fallaban en Windows (en el CI de Linux el orden de las clases lo escondía). Con una base por contexto, cada uno migra la suya con su propio pool, y sin caducidad la conexión de Flyway vive lo que su contexto. Lo vigila `TestDatabasePerContextIntegrationTest`. Por el mismo motivo, el backend del E2E (`frontend/playwright.config.ts`) y el de la pila del navegador llevan `SPRING_DATASOURCE_HIKARI_MAX_LIFETIME=0`.
- **Test de planes de ejecución estables.** `PostgresTitleSearchIntegrationTest` comprueba que la búsqueda usa el índice GIN. La de series lleva un `EXISTS` sobre `episodes`, así que el planificador también mira las estadísticas de esa tabla: el test inserta episodios de relleno y hace `VACUUM ANALYZE` de **las dos** tablas (si no, las estadísticas dependían de cuándo pasaba autovacuum y el test fallaba de vez en cuando en el CI).
- **Limpieza**: la mayoría usan `@Transactional`, que deshace todo al acabar cada test. Las que necesitan que los datos se confirmen de verdad (favoritos, catálogo, conteo de consultas) no lo usan y borran la base de datos en `@BeforeEach`/`@AfterEach`.
- **Rate limiting**: `RateLimitingIntegrationTest` baja los límites con `@TestPropertySource` y usa una IP y un email distintos en cada test, porque los contadores viven en memoria durante toda la ejecución.
- **Correo y verificación** (capítulo 10.5): con el perfil `test` los correos van a `MemoryEmailSender` y, salvo en `EmailAsyncDispatchIntegrationTest`, se envían en el mismo hilo, así que un test lee el enlace justo después de la petición. Los tests que necesitan un usuario que pueda iniciar sesión lo dejan confirmado con `support/TestAccounts.markEmailVerified`. Clases: `RegistrationIntegrationTest`, `EmailVerificationIntegrationTest`, `E2eEmailInboxIntegrationTest` (la bandeja solo existe con `e2e`), `EmailVerificationSecurityIntegrationTest` (login 403, sesiones de cuentas pendientes, límites) y los unitarios `RegistrationServiceTest`, `EmailVerificationServiceTest`, `EmailDispatcherTest`, `EmailSenderConfigTest` (qué emisor se elige y que `prod` sin SMTP no arranca) y `AccountEmailsTest`.

**Tests unitarios** (con Mockito): prueban una clase aislada, simulando sus dependencias. Por ejemplo, `FavoriteServiceTest` simula que el repositorio lanza una violación de clave duplicada para comprobar la traducción a 409 sin necesitar dos hilos reales.

**Tests contra PostgreSQL real** (paquete `postgres`): H2 se parece a PostgreSQL pero no es igual, y puede ocultar errores (ya ocultó el de la búsqueda con `İ`). Estos tests extienden `PostgresIntegrationTestSupport`, que arranca un contenedor Docker `postgres:16` compartido por todos. Prueban migraciones, adopción de bases antiguas, concurrencia real de favoritos y diferencias de orden y búsqueda. Con `@Testcontainers(disabledWithoutDocker = true)`, si Docker no está en marcha **se omiten** en vez de fallar.

```
.\mvnw.cmd test "-Dtest=Postgres*"     # solo los de PostgreSQL
.\mvnw.cmd test "-Dtest=!Postgres*"    # todos menos esos
```

### 22.3 Tests del frontend

- **Vitest + Testing Library** (`*.test.ts(x)` junto al código): prueban la lógica (`apiFetch`, validación, `buildCatalogRows`…) y los componentes **como los usaría una persona**: buscan elementos por su rol y su texto (`getByRole('button', { name: 'Iniciar sesión' })`), no por clases CSS. Si un test no encuentra un elemento por su rol, suele ser un problema de accesibilidad. Se ejecutan en `jsdom` (un navegador simulado), con algunas simulaciones en `src/test/setup.ts` (por ejemplo, `<dialog>`, que jsdom no implementa).
- **Playwright** (`frontend/e2e/`): abre un Chromium real y recorre la aplicación de verdad (registro, login, catálogo, favoritos, buscador, teclado, responsive en 375/768/1280 px). Levanta **su propio backend** en el puerto 8099 con H2 en memoria y su propio Vite en el 5199, siembra 25 películas por la API con un administrador temporal y lo apaga todo al terminar. No toca tu base de datos ni tus puertos 8080 y 5173. Las portadas se siembran como rutas propias (`/covers/...`), que son las únicas no `https` que acepta la API.
- **Usuarios con el correo confirmado y la bandeja del E2E.** Una cuenta recién registrada no puede iniciar sesión hasta confirmar su correo (el login le responde el mismo 401 `INVALID_CREDENTIALS` que a una contraseña incorrecta, y cuenta como intento; ver 20.5 bis). Con el perfil `e2e` el backend no envía correos: los guarda en una bandeja en memoria (`MemoryEmailSender`) que solo un administrador puede leer con `GET /api/admin/e2e/emails?to=…` (el endpoint no existe en `dev` ni en `prod`). `e2e/support/api.ts` la usa como haría una persona con su buzón: `registerUser` (espera el 202) → `waitForEmail` (consulta la bandeja con `expect.poll` hasta que llega el correo, porque el envío es asíncrono; nunca con una espera fija; con `alreadySeen` espera al correo de un reenvío y no devuelve el anterior) → `verificationLink`/`verificationToken` (sacan el enlace `/verificar-email#token=…` del cuerpo) → `confirmEmailApi`. `registerVerifiedUser` encadena los tres pasos y `createUserWithToken` (el fixture `user`) además inicia sesión. La sesión de administrador para leer la bandeja se reutiliza en cada *worker* y se renueva si caduca. `playwright.config.ts` le pasa al backend `STREAMBOX_PUBLIC_URL` = el Vite de la suite (los enlaces se abren tal cual llegan), sube los límites por IP de confirmar y reenviar y quita el límite silencioso por cuenta (`STREAMBOX_EMAIL_RESEND_MIN_INTERVAL=0s` y un `MAX_PER_WINDOW` alto): con él, un reenvío justo después del registro respondería 202 sin enviar nada. El flujo completo (abrir el enlace no confirma, el botón sí, el token sale de la URL, enlace usado o sustituido, login de una cuenta pendiente: el mismo 401 que una contraseña incorrecta, con la pista y «Reenviar el correo de confirmación») está en `e2e/email-verification.spec.ts`; que el registro con un correo que ya tiene cuenta enseñe la misma pantalla y solo cambie el correo que llega («Ya tienes una cuenta en StreamBox»), en `e2e/auth.spec.ts`.
- **Specs que modifican el catálogo** (`admin-peliculas.spec.ts` y `admin-series.spec.ts`: crean, editan y borran títulos) van en un proyecto aparte, `catalogo-mutable`, que Playwright solo empieza cuando el resto ha terminado. Mientras existe una película creada por un test, ella pasa a ser la más reciente, y los tests que comprueban el banner o «Mostrando 25 de 25» fallarían según el orden. Contrapartida: si falla algún test del proyecto principal, este se omite. Para ejecutarlo solo: `npx playwright test admin-peliculas admin-series --no-deps`.
- **La caché en los tests.** Cada test tiene su propio `QueryClient` (`src/test/queryClient.tsx`): ninguno ve lo que cargó otro. Ver 19.3.
- **El tiempo en los tests.** Ningún test de Vitest espera tiempo real. Los que dependen de un debounce (buscador de la barra, buscador del panel, vista previa de la portada) usan el reloj falso de `src/test/fakeTimers.ts`: `installManualTimers()` en `beforeEach` y `passTime(ms)` para dejar pasar el tiempo. Así se comprueba el retraso exacto (nada a los 299 ms, la petición a los 300) y el resultado no depende de lo cargada que esté la máquina. Con el reloj real y `waitFor` (1 s), algunos fallaban a veces con la suite en paralelo.
- **Esperar como una persona en E2E.** Antes de pulsar en el formulario de película se espera a que esté completo (`waitForMovieForm(page)` en `e2e/support/fixtures.ts`). Los géneros llegan aparte y, al aparecer, desplazan los botones 128 px en móvil. Playwright solo comprueba qué hay bajo el puntero en el primer evento del clic, así que el `mouseup` podía caer en otro elemento.
- **La barra móvil que se aparta.** En móvil la barra se esconde al bajar (`useHideOnScroll`). Un test que baja al final y pulsa un enlace de la barra debe revelarla antes, como una persona: `revealMobileNavbar(page)` (`e2e/support/fixtures.ts`) sube un poco con la rueda y espera a que la barra esté arriba, sin `data-navbar-away` ni animaciones en curso y con la página quieta. Si no, Playwright la da por «estable» a mitad de su transición de vuelta y el clic cae fuera (`movies.spec.ts`, fallo intermitente con carga encontrado el 2026-11-24).
- **La URL no dice qué hay en pantalla.** `toHaveURL` no prueba que la ruta nueva esté pintada: React Router cambia de ruta dentro de `startTransition`, así que `pushState` actualiza la URL al instante y la página nueva se pinta después. En ese hueco sigue la anterior, y un `getByLabel` puede caer en un campo suyo con la misma etiqueta. Pasó en el CI: el correo se escribió en el formulario de reenvío de `/verificar-email`, el login se quedó sin él y el test falló en dos pushes a `main` (un runner lento abre ese hueco; en local casi nunca). Tras navegar con un clic hay que esperar a algo propio de la página de destino: `waitForLoginPage(page)` (su `<h1>`) y `waitForAdminSearchResults(page, term)` (el `<caption>` de esa búsqueda y que `aria-busy` desaparezca: con `keepPreviousData`, la fila buscada puede ser de la tabla anterior). Una persona no puede escribir en ese hueco: es una carrera del test, no de la app.

### 22.4 Regla del proyecto

Cada bug corregido deja un test que **falla sin el arreglo**. Se comprueba quitando el arreglo temporalmente: si el test sigue pasando, no protege nada.

---

## 23. Recetas

### 23.1 Añadir un endpoint nuevo

Ejemplo: `GET /api/movies/{id}/similar` (ya existe: §14.7 sirve de modelo completo).

1. **Servicio**: método en `MovieService` con `@Transactional(readOnly = true)` que devuelva DTOs (mapeo dentro de la transacción).
2. **Controlador**: método en `MovieController` con `@GetMapping("/{id}/similar")`, `@Operation` y `@ApiResponses` en español con los códigos reales (401, 404…).
3. **Seguridad**: comprueba qué regla de `SecurityConfig` le aplica. `GET /api/movies/**` ya exige autenticación; si fuera solo para administradores, habría que añadir una regla **antes** de esa.
4. **Errores**: si hay un caso nuevo, crea una excepción de dominio (heredando de `ResourceNotFoundException` si es un 404) y, si hace falta, su `ErrorCode` y su manejador.
5. **Tests**: de integración con MockMvc (éxito, 401 sin token, 404, parámetros inválidos) y, si es un listado, comprueba que no hay N+1.
6. **Documentación**: tabla de endpoints del README y el plan de acción.

### 23.2 Añadir una columna a una tabla

Ejemplo: `age_rating` en `movies`.

1. **Migración nueva**: `V4__add_movie_age_rating.sql`, en SQL que funcione en PostgreSQL y en H2. Piensa qué pasa con las filas existentes (¿`NOT NULL` con valor por defecto?).
2. **Entidad**: añade el campo a `Movie` con su `@Column`.
3. **DTOs y mapper**: `MovieRequest` (con validación), `MovieResponse` y `MovieMapper`.
4. **Arranca la aplicación**: Hibernate valida que entidad y migración coinciden.
5. **Tests**: `FlywaySchemaIntegrationTest` y `PostgresSchemaIntegrationTest` para la columna y sus restricciones.
6. **Nunca** edites una migración ya aplicada (V1 a V4).

### 23.3 Añadir una pantalla al frontend

1. Componente en `pages/`, con `useDocumentTitle` y un único `<h1>`.
2. Ruta en `App.tsx` dentro del bloque de `RequireAuth` si es privada.
3. Datos con `apiFetch` (nunca `fetch` directo) y los tres estados: cargando (`LoadingState`), vacío (`EmptyState`) y error con reintento (`ErrorState`).
4. Estilos con clases de Tailwind y tokens; nada de `style={{}}`.
5. Tests con Vitest (y Playwright si es un flujo importante).
6. Comprueba: `npm run build`, `npm run lint`, `npm run test`.

### 23.4 Añadir una sección a la barra superior

Crea la página y su ruta (23.3) y añade un `NavLink` en `components/Navbar.tsx`, como los de «Películas» y «Series». Sin `end`, para que quede marcado también en sus subrutas. Comprueba que la barra sigue cabiendo a 375 y 768 px, también con «Administrar»: lo vigila `e2e/responsive.spec.ts`. Actualiza el orden de tabulación que comprueba `e2e/accessibility.spec.ts`.

---

## 24. Glosario

| Término | Significado |
| :--- | :--- |
| **Bean** | Objeto creado y gestionado por Spring (servicios, repositorios, controladores…) |
| **BCrypt** | Algoritmo de hash de contraseñas, lento a propósito y con sal |
| **BOLA / IDOR** | Vulnerabilidad: acceder a datos de otro usuario cambiando un id en la petición |
| **CSRF** | Ataque que aprovecha las cookies que el navegador envía solo. StreamBox lo mitiga con `SameSite=Strict` y exigiendo la cabecera `X-Requested-With` en las peticiones que modifican datos |
| **Debounce** | Esperar a que el usuario deje de escribir antes de actuar |
| **DTO** | *Data Transfer Object*: objeto que entra o sale por la API, separado de la entidad |
| **Entidad** | Clase Java que representa una fila de una tabla (JPA) |
| **Flyway** | Herramienta que aplica migraciones SQL en orden y una sola vez |
| **H2** | Base de datos en memoria usada en los tests |
| **Hibernate** | Implementación de JPA: traduce entre objetos Java y SQL |
| **Idempotente** | Que se puede ejecutar varias veces con el mismo resultado |
| **Inyección de dependencias** | Spring pasa a cada clase los objetos que necesita por su constructor |
| **JPA** | Especificación Java para guardar objetos en bases de datos relacionales |
| **JPQL** | Lenguaje de consultas de JPA, sobre entidades en lugar de tablas |
| **JWT** | Token firmado que identifica al usuario en cada petición (viaja en la cookie HttpOnly `streambox_token`) |
| **LAZY** | Carga diferida: una relación no se lee de la base de datos hasta que se usa |
| **Migración** | Script SQL versionado que cambia el esquema |
| **N+1** | Problema de rendimiento: 1 consulta para N elementos + 1 consulta extra por cada uno |
| **Optimista (actualización)** | Cambiar la interfaz antes de que responda el servidor y deshacer si falla |
| **Perfil** | Conjunto de configuración por entorno (`dev`, `prod`, `test`) |
| **Proxy (Vite)** | Reenvío de `/api` del puerto 5173 al 8080 |
| **Rate limiting** | Limitar cuántas peticiones se aceptan en un tiempo |
| **SPA** | *Single Page Application*: la página no se recarga al navegar |
| **SQLSTATE** | Código estándar de 5 caracteres que identifica el tipo de error SQL |
| **Stateless** | El servidor no guarda estado de sesión entre peticiones |
| **Testcontainers** | Librería que arranca contenedores Docker (aquí PostgreSQL) para los tests |
| **Transacción** | Grupo de operaciones que se aplican todas o ninguna |
