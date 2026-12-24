// Runs before the page is drawn, so it never flashes in the wrong theme. Dark unless chosen otherwise.
document.documentElement.dataset.theme = localStorage.getItem('theme') ?? 'dark'
document.documentElement.classList.toggle('popup', location.search === '?popup')
