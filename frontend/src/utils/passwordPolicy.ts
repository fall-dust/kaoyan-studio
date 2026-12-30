/**
 * 前端登录密码校验规则：与后端 RegistrationPolicy.validatePassword 严格一致。
 * 登录注册、个人中心改密、后台建号统一复用，避免多套强度口径。
 */
export const COMMON_WEAK_PASSWORDS = new Set([
  '12345678', '123456789', '1234567890', 'password', 'password1', 'qwertyui', 'qwerty123',
  '11111111', '88888888', '00000000', 'iloveyou', 'admin123', 'abc12345', '1q2w3e4r', '1qaz2wsx',
])

export function passwordPolicyError(pw: string | null | undefined): string {
  if (!pw) return '请设置登录密码'
  const len = [...pw].length
  if (len < 8 || len > 64 || new TextEncoder().encode(pw).length > 72) return '密码需为 8–64 位，且不超过 72 字节'
  if (/^\s|\s$/.test(pw)) return '密码首尾不能包含空格'
  if (/[\u0000-\u001f\u007f]/.test(pw)) return '密码不能包含控制字符'
  if (!/[\p{L}]/u.test(pw) || !/\p{N}/u.test(pw)) return '密码需同时包含字母和数字'
  if (COMMON_WEAK_PASSWORDS.has(pw.toLowerCase())) return '密码过于常见，请换一组更不容易猜到的组合'
  return ''
}

export const PASSWORD_POLICY_PLACEHOLDER = '8–64 位，需同时包含字母和数字'
