import React, { Component, ErrorInfo, ReactNode } from 'react'
import { i18n } from './i18n'
import { Icon } from './icons'
import { M3Alert, M3Button, M3Card } from './ui/m3'

interface Props {
  children: ReactNode
  fallback?: ReactNode
}

interface State {
  hasError: boolean
  error: Error | null
}

export class ErrorBoundary extends Component<Props, State> {
  public state: State = {
    hasError: false,
    error: null,
  }

  public static getDerivedStateFromError(error: Error): State {
    return { hasError: true, error }
  }

  public componentDidCatch(error: Error, errorInfo: ErrorInfo) {
    console.error('Uncaught React error:', error, errorInfo)
  }

  private handleReset = () => {
    this.setState({ hasError: false, error: null })
    if (typeof window !== 'undefined') {
      location.replace('/library/')
    }
  }

  private handleBackToShelf = () => {
    this.setState({ hasError: false, error: null })
    if (typeof window !== 'undefined') {
      location.assign('/library/')
    }
  }

  public render() {
    if (this.state.hasError) {
      if (this.props.fallback) {
        return this.props.fallback
      }
      return (
        <div className="m3-center-page">
          <M3Card variant="outlined" className="m3-error-card">
            <div className="m3-stack" style={{ gap: 16 }}>
              <M3Alert
                tone="error"
                icon={<Icon name="alert" size={18} />}
                title={i18n.t('errorBoundary.title')}
              >
                {this.state.error?.message || i18n.t('errorBoundary.desc')}
              </M3Alert>
              <div className="m3-row" style={{ justifyContent: 'center', gap: 10 }}>
                <M3Button variant="filled" onClick={this.handleReset}>
                  {i18n.t('errorBoundary.retry')}
                </M3Button>
                <M3Button variant="outlined" onClick={this.handleBackToShelf}>
                  {i18n.t('errorBoundary.backHome')}
                </M3Button>
              </div>
            </div>
          </M3Card>
        </div>
      )
    }

    return this.props.children
  }
}
