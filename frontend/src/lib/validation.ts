/**
 * Validación en el cliente de los formularios de cuenta: registro y «Editar
 * perfil» (nombre y contraseña).
 *
 * Replica las restricciones de `CreateUserRequest` (backend) para dar
 * respuesta inmediata sin ir al servidor. Es solo comodidad: la validación del
 * servidor es la que manda y sus errores (`validationErrors`) también se muestran.
 */
import type { RegisterRequest } from './types';

/** Límites de `CreateUserRequest` (`@Size`). */
export const USERNAME_MIN = 3;
export const USERNAME_MAX = 50;
/**
 * Política de contraseñas del registro: de 12 a 64 caracteres.
 *
 * - **Mínimo 12**: la longitud es lo que más dificulta adivinar una contraseña
 *   por fuerza bruta; con 8 caracteres caben demasiadas contraseñas débiles.
 * - **Máximo 64**: suficiente para frases de contraseña y para los gestores de
 *   contraseñas. Un tope evita textos enormes y queda por debajo del límite de
 *   BCrypt (el algoritmo con el que el backend las guarda solo tiene en cuenta
 *   los primeros 72 bytes).
 *
 * El servidor rechaza además las contraseñas comunes y las que contienen el
 * nombre de usuario o el correo. Esas reglas NO se copian aquí: la lista de
 * contraseñas comunes vive en el backend (duplicarla en el cliente la haría
 * pública y la desincronizaría); su motivo llega en `validationErrors.password`
 * y la pantalla lo pinta junto al campo.
 */
export const PASSWORD_MIN = 12;
export const PASSWORD_MAX = 64;

/** Errores por campo; un campo sin error no aparece. */
export type RegisterErrors = Partial<Record<keyof RegisterRequest, string>>;

/**
 * Comprueba los datos de registro.
 *
 * El formato de correo es deliberadamente permisivo (algo antes y después de
 * una `@`): el backend aplica la regla definitiva y no conviene rechazar aquí
 * direcciones que él aceptaría.
 *
 * @param values datos ya recortados (`trim`) de usuario y correo
 * @returns los errores encontrados; objeto vacío si todo es válido
 */
export function validateRegistration(values: RegisterRequest): RegisterErrors {
  const errors: RegisterErrors = {};

  const usernameProblem = usernameError(values.username);
  if (usernameProblem) errors.username = usernameProblem;

  const emailProblem = emailError(values.email);
  if (emailProblem) errors.email = emailProblem;

  const passwordProblem = newPasswordLengthError(values.password);
  if (passwordProblem) errors.password = passwordProblem;

  return errors;
}

/**
 * Error de un correo electrónico (registro y «pedir un enlace nuevo» de la
 * confirmación del correo), o `undefined` si es válido. Formato permisivo a
 * propósito (algo antes y después de una `@`): manda la regla del backend.
 *
 * @param email correo ya recortado (`trim`)
 */
export function emailError(email: string): string | undefined {
  if (!email) return 'Introduce tu correo electrónico.';
  if (!/^[^\s@]+@[^\s@]+$/.test(email)) return 'Introduce un correo electrónico válido.';
  return undefined;
}

/**
 * Error de longitud de un nombre de usuario (registro y «Editar perfil»), o
 * `undefined` si es válido. Recibe el nombre ya normalizado.
 *
 * @param username nombre ya recortado (ver {@link normalizeUsername})
 */
export function usernameError(username: string): string | undefined {
  return username.length < USERNAME_MIN || username.length > USERNAME_MAX
    ? `El nombre de usuario debe tener entre ${USERNAME_MIN} y ${USERNAME_MAX} caracteres.`
    : undefined;
}

/** Error de longitud de una contraseña NUEVA (registro y cambio de contraseña), o `undefined` si es válida. */
export function newPasswordLengthError(password: string): string | undefined {
  return password.length < PASSWORD_MIN || password.length > PASSWORD_MAX
    ? `La contraseña debe tener entre ${PASSWORD_MIN} y ${PASSWORD_MAX} caracteres.`
    : undefined;
}

/**
 * Normaliza un nombre de usuario como lo hará el servidor en `PATCH /api/users/me`:
 * sin espacios en los extremos y con los interiores repetidos reducidos a uno.
 * Así la longitud que se comprueba aquí es la que medirá él, y «ana  » no cuenta
 * como un cambio respecto a «ana». (El servidor quita además caracteres
 * invisibles; ese caso raro lo resuelve su propio error.)
 *
 * @param username texto tal cual lo escribió el usuario
 */
export function normalizeUsername(username: string): string {
  return username.trim().replace(/\s+/g, ' ');
}

/** Datos del formulario «Cambiar contraseña»: los del cuerpo más la repetición, que no se envía. */
export interface PasswordChangeValues {
  currentPassword: string;
  newPassword: string;
  confirmPassword: string;
}

/** Errores por campo del formulario «Cambiar contraseña»; un campo sin error no aparece. */
export type PasswordChangeErrors = Partial<Record<keyof PasswordChangeValues, string>>;

/**
 * Comprueba el formulario «Cambiar contraseña» antes de enviarlo.
 *
 * Replica lo que el servidor puede saber sin consultar nada: que haya
 * contraseña actual, la longitud de la nueva (la misma regla que el registro) y
 * que sea distinta de la actual. Lo que solo sabe él (que la actual sea la
 * correcta, que la nueva no sea común ni contenga tu usuario o correo) llega en
 * `validationErrors` y se pinta junto al campo. Comprobarlo aquí además ahorra
 * intentos: cada 15 minutos el servidor solo deja 5 fallos de la contraseña actual
 * y 10 intentos en total (ver `passwordRateLimitMessage` de `lib/profile.ts`).
 *
 * Las contraseñas nunca se recortan: los espacios cuentan.
 *
 * @param values los tres campos del formulario
 * @returns los errores encontrados; objeto vacío si todo es válido
 */
export function validatePasswordChange(values: PasswordChangeValues): PasswordChangeErrors {
  const errors: PasswordChangeErrors = {};
  if (!values.currentPassword) errors.currentPassword = 'Introduce tu contraseña actual.';

  const lengthProblem = newPasswordLengthError(values.newPassword);
  if (lengthProblem) errors.newPassword = lengthProblem;
  else if (values.newPassword === values.currentPassword) {
    errors.newPassword = 'La nueva contraseña debe ser distinta de la actual.';
  }

  if (!values.confirmPassword) errors.confirmPassword = 'Repite la nueva contraseña.';
  else if (values.confirmPassword !== values.newPassword) errors.confirmPassword = 'Las contraseñas no coinciden.';

  return errors;
}

/** Datos del formulario «Elige una contraseña nueva» (`/restablecer-contrasena`): la nueva y su repetición, que no se envía. */
export interface PasswordResetValues {
  newPassword: string;
  confirmPassword: string;
}

/** Errores por campo de ese formulario; un campo sin error no aparece. */
export type PasswordResetErrors = Partial<Record<keyof PasswordResetValues, string>>;

/**
 * Comprueba el formulario «Elige una contraseña nueva» antes de enviarlo.
 *
 * Solo lo que se sabe sin el servidor: la longitud (la misma regla que el
 * registro) y que la repetición coincida. Lo demás de la política (que no sea
 * común, que no contenga el usuario ni el correo de la cuenta) solo lo sabe él,
 * porque aquí ni siquiera se conoce de qué cuenta es el enlace: llega en
 * `validationErrors.newPassword` y se pinta junto al campo, y entonces el enlace
 * sigue valiendo para volver a intentarlo.
 *
 * Las contraseñas nunca se recortan: los espacios cuentan.
 *
 * @param values los dos campos del formulario
 * @returns los errores encontrados; objeto vacío si todo es válido
 */
export function validatePasswordReset(values: PasswordResetValues): PasswordResetErrors {
  const errors: PasswordResetErrors = {};
  const lengthProblem = newPasswordLengthError(values.newPassword);
  if (lengthProblem) errors.newPassword = lengthProblem;

  if (!values.confirmPassword) errors.confirmPassword = 'Repite la contraseña nueva.';
  else if (values.confirmPassword !== values.newPassword) errors.confirmPassword = 'Las contraseñas no coinciden.';

  return errors;
}
