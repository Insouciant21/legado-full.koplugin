import { FormEvent, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, setCsrfToken } from './api'
import { Icon } from './icons'
import { Logo } from './Logo'
import { M3Alert, M3Button, M3Card, M3TextField } from './ui/m3'

export interface LoginProps {
  onLogin: () => void
}

export function Login({ onLogin }: LoginProps) {
  const { t } = useTranslation()
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    setBusy(true)
    setError('')
    try {
      const result = await api.login(password)
      setCsrfToken(result.csrfToken)
      onLogin()
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : t('login.failed'))
    } finally {
      setBusy(false)
    }
  }

  return (
    <main className="m3-center-page">
      <M3Card variant="outlined" className="m3-auth-card">
        <form onSubmit={submit} className="m3-stack" style={{ gap: 20 }}>
          <div className="m3-stack" style={{ alignItems: 'center', textAlign: 'center', gap: 10 }}>
            <div
              style={{
                width: 64,
                height: 64,
                borderRadius: 20,
                backgroundColor: 'rgb(var(--mdui-color-primary-container))',
                color: 'rgb(var(--mdui-color-on-primary-container))',
                display: 'grid',
                placeItems: 'center',
              }}
            >
              <Logo size={36} />
            </div>
            <h1 className="m3-title-lg">{t('login.brand')}</h1>
          </div>

          <M3TextField
            autoFocus
            type="password"
            togglePassword
            label={t('login.password')}
            placeholder={t('login.passwordPlaceholder')}
            value={password}
            onChange={setPassword}
            icon={<Icon name="key" size={18} />}
            required
          />

          {error && (
            <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
              {error}
            </M3Alert>
          )}

          <M3Button type="submit" variant="filled" fullWidth loading={busy}>
            {busy ? t('login.submitting') : t('login.submit')}
          </M3Button>
        </form>
      </M3Card>
    </main>
  )
}
