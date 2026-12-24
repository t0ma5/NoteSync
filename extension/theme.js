// Runs before the page is drawn, so it never flashes in the wrong theme. Dark unless light was chosen.
document.documentElement.dataset.theme = localStorage.getItem('theme') === 'light' ? 'light' : 'dark'
document.documentElement.classList.toggle('popup', location.search === '?popup')
