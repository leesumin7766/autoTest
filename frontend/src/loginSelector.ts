// 화면 요소 HTML(<input id="…" type="email" …>)을 붙여 넣은 경우 CSS·Playwright 선택자로 바꾼다.
// React 가 만든 자동 id(_r_1_, :r0:, radix-…)는 새로고침마다 바뀌므로 쓰지 않는다.
const unstableId = /^(_r_|:r|radix-|mui-|headlessui-)|^[\d_:-]+$|_R_/
const quote = (value: string) => `"${value.replace(/\\/g, '\\\\').replace(/"/g, '\\"')}"`

export function selectorFromHtml(value: string): { selector: string; converted: boolean } {
  const text = value.trim()
  if (!text.startsWith('<')) return { selector: value, converted: false }
  const element = new DOMParser().parseFromString(text, 'text/html').body.firstElementChild
  if (!element) return { selector: '', converted: true }
  const tag = element.tagName.toLowerCase()
  const id = element.getAttribute('id') || ''
  if (id && !unstableId.test(id)) return { selector: `#${CSS.escape(id)}`, converted: true }
  for (const name of ['data-testid', 'name', 'aria-label', 'placeholder'] as const) {
    const attribute = element.getAttribute(name)
    if (attribute) return { selector: `${tag}${tag === 'input' && element.getAttribute('type') ? `[type=${quote(element.getAttribute('type')!)}]` : ''}[${name}=${quote(attribute)}]`, converted: true }
  }
  // 입력칸 안에 들어 있는 경우(라벨·감싼 div를 통째로 복사)
  const input = element.matches('input') ? element : element.querySelector('input')
  if (input?.getAttribute('type')) return { selector: `input[type=${quote(input.getAttribute('type')!)}]`, converted: true }
  const label = (element.textContent || '').trim().replace(/\s+/g, ' ').slice(0, 60)
  if (label) return { selector: `${tag}:has-text(${quote(label)})`, converted: true }
  const type = element.getAttribute('type')
  return { selector: type ? `${tag}[type=${quote(type)}]` : '', converted: true }
}
