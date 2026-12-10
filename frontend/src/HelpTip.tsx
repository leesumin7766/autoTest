import { useId, useState, type ReactNode } from 'react'

/** "?" 버튼: 누르면 설명을 펼친다. 화면에 늘 떠 있는 안내 문구 대신 쓴다 */
export function HelpTip({ children, label = '도움말' }: { children: ReactNode; label?: string }) {
  const [open, setOpen] = useState(false)
  const id = useId()
  return <span className="help-tip">
    <button type="button" className="help-tip-button" aria-expanded={open} aria-controls={id} aria-label={label}
      onClick={event => { event.preventDefault(); setOpen(value => !value) }}>?</button>
    {open && <span id={id} role="note" className="help-tip-text">{children}</span>}
  </span>
}
