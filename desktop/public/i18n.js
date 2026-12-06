const saved = localStorage.getItem('language');
let language = saved === 'hu' || saved === 'en'
  ? saved
  : (navigator.language?.toLowerCase().startsWith('hu') ? 'hu' : 'en');

export const t = (en, hu) => language === 'hu' ? hu : en;
export const currentLanguage = () => language;

export function translate() {
  document.documentElement.lang = language;
  for (const node of document.querySelectorAll('[data-hu]')) {
    node.dataset.en ??= node.textContent;
    node.textContent = language === 'hu' ? node.dataset.hu : node.dataset.en;
  }
  for (const node of document.querySelectorAll('[data-hu-placeholder]')) {
    node.dataset.enPlaceholder ??= node.getAttribute('placeholder') || '';
    node.setAttribute('placeholder', language === 'hu' ? node.dataset.huPlaceholder : node.dataset.enPlaceholder);
  }
  const btn = document.getElementById('language');
  if (btn) btn.textContent = language === 'hu' ? 'HU / EN' : 'EN / HU';
}

export function toggleLanguage() {
  language = language === 'hu' ? 'en' : 'hu';
  localStorage.setItem('language', language);
  translate();
}
