(function () {
  'use strict'

  const byId = id => document.getElementById(id)
  const elements = {
    back: byId('back-button'),
    bookTitle: byId('book-title'),
    chapterCount: byId('chapter-count'),
    progressBar: byId('progress-bar'),
    progressFill: byId('progress-fill'),
    chapterNumber: byId('chapter-number'),
    chapterTitle: byId('chapter-title'),
    chapterContent: byId('chapter-content'),
    previous: byId('previous-button'),
    next: byId('next-button'),
    bookmark: byId('bookmark-button'),
    bookmarkIcon: document.querySelector('.bookmark-icon'),
    bookmarkLabel: byId('bookmark-label'),
    bookmarkCount: byId('bookmark-count'),
    bookmarkList: byId('bookmark-list'),
    emptyBookmarks: byId('empty-bookmarks'),
    version: byId('version-label'),
    status: byId('status-line'),
    error: byId('error-line')
  }

  const state = {
    book: null,
    chapter: 0,
    bookmarks: [],
    version: '',
    ready: false
  }
  let readyCalled = false

  function setStatus(message, isError) {
    elements.status.textContent = message
    elements.status.classList.toggle('is-error', Boolean(isError))
  }

  function showError(message) {
    state.ready = false
    updateControls()
    elements.error.textContent = message
    elements.error.hidden = false
    setStatus('阅读器未能完成初始化', true)
  }

  function updateControls() {
    const hasBook = Boolean(state.book)
    const chapterCount = hasBook ? state.book.chapters.length : 0
    elements.back.disabled = !state.ready
    elements.previous.disabled = !state.ready || state.chapter <= 0
    elements.next.disabled = !state.ready || state.chapter >= chapterCount - 1
    elements.bookmark.disabled = !state.ready
    elements.bookmarkList.querySelectorAll('button').forEach(button => {
      button.disabled = !state.ready
    })
  }

  function validateBook(rawBook) {
    if (typeof rawBook !== 'string' || rawBook.trim() === '') {
      throw new Error('本地书籍文件为空。')
    }

    let book
    try {
      book = JSON.parse(rawBook)
    } catch (_) {
      throw new Error('本地书籍文件不是有效的 JSON。')
    }

    if (!book || typeof book !== 'object' || typeof book.title !== 'string' || !book.title.trim()) {
      throw new Error('书籍信息缺少书名。')
    }
    if (!Array.isArray(book.chapters) || book.chapters.length === 0) {
      throw new Error('书籍中没有可阅读的章节。')
    }

    book.chapters.forEach((chapter, chapterIndex) => {
      if (!chapter || typeof chapter.title !== 'string' || !Array.isArray(chapter.blocks)) {
        throw new Error('第 ' + String(chapterIndex + 1) + ' 章的内容格式不完整。')
      }

      chapter.blocks.forEach(block => {
        if (!block || typeof block !== 'object') {
          throw new Error('章节内容格式不完整。')
        }
        if (Object.prototype.hasOwnProperty.call(block, 'text')) {
          if (typeof block.text !== 'string') throw new Error('章节文字格式不正确。')
          return
        }
        if (Object.prototype.hasOwnProperty.call(block, 'image')) {
          if (typeof block.image !== 'string' || !/^(?!\.{1,2}$)[A-Za-z0-9][A-Za-z0-9._-]*$/.test(block.image)) {
            throw new Error('章节插图文件名无效。')
          }
          if (block.alt != null && typeof block.alt !== 'string') {
            throw new Error('章节插图说明格式不正确。')
          }
          return
        }
        throw new Error('章节包含无法识别的内容。')
      })

    })

    return book
  }

  function readProgress(rawProgress, chapterCount) {
    if (rawProgress === '') return { chapter: 0, bookmarks: [] }
    if (typeof rawProgress !== 'string') throw new Error('阅读进度数据格式不正确。')

    let saved
    try {
      saved = JSON.parse(rawProgress)
    } catch (_) {
      throw new Error('已保存的阅读进度无法识别。')
    }
    if (!saved || typeof saved !== 'object' || Array.isArray(saved)) {
      throw new Error('已保存的阅读进度无法识别。')
    }

    const chapter = Number.isInteger(saved.chapter) && saved.chapter >= 0 && saved.chapter < chapterCount
      ? saved.chapter
      : 0
    const bookmarks = Array.isArray(saved.bookmarks)
      ? Array.from(new Set(saved.bookmarks.filter(index => Number.isInteger(index) && index >= 0 && index < chapterCount))).sort((a, b) => a - b)
      : []
    return { chapter, bookmarks }
  }

  function updateProgress() {
    const count = state.book.chapters.length
    const current = state.chapter + 1
    const percentage = Math.round((current / count) * 100)
    elements.chapterCount.textContent = String(current).padStart(2, '0') + ' / ' + String(count).padStart(2, '0')
    elements.progressFill.style.width = String(percentage) + '%'
    elements.progressBar.setAttribute('aria-valuenow', String(percentage))
    elements.chapterNumber.textContent = '第 ' + String(current) + ' 章'
    elements.chapterTitle.textContent = state.book.chapters[state.chapter].title
    elements.bookTitle.textContent = state.book.title
  }

  function appendImage(block, isFirstImage) {
    const figure = document.createElement('figure')
    figure.className = 'chapter-figure'

    const image = document.createElement('img')
    image.alt = typeof block.alt === 'string' ? block.alt : ''
    image.loading = isFirstImage ? 'eager' : 'lazy'
    image.decoding = 'async'

    let imagePromise = null
    if (isFirstImage) {
      imagePromise = new Promise((resolve, reject) => {
        image.addEventListener('load', resolve, { once: true })
        image.addEventListener('error', () => reject(new Error('首张插图加载失败，请检查本地图片资源。')), { once: true })
      })
    } else {
      image.addEventListener('error', () => setStatus('本章插图暂时无法加载', true), { once: true })
    }

    image.src = 'library/' + block.image
    figure.append(image)

    if (image.alt) {
      const caption = document.createElement('figcaption')
      caption.textContent = image.alt
      figure.append(caption)
    }

    if (isFirstImage && image.complete) {
      if (image.naturalWidth > 0) {
        imagePromise = Promise.resolve()
      } else {
        imagePromise = Promise.reject(new Error('首张插图加载失败，请检查本地图片资源。'))
      }
    }

    return { figure, imagePromise }
  }

  function readRoute() {
    if (typeof PhoneHW.openRoute !== 'function') return null
    const raw = PhoneHW.openRoute()
    if (raw === '') return null
    let route
    try { route = JSON.parse(raw) } catch (_) { route = null }
    const chapter = state.book.chapters[route?.chapter]
    const block = chapter?.blocks?.[route?.block]
    if (route?.kind !== 'reader.paragraph' || !Number.isInteger(route.chapter) ||
        !Number.isInteger(route.block) || typeof block?.text !== 'string' || !block.text.trim() ||
        (route.block === 0 && block.text === chapter.title) || typeof PhoneHW.acceptRoute !== 'function') {
      throw new Error('段落位置无效，请重新搜索。')
    }
    return route
  }

  function focusParagraph(target) {
    // Late lazy images above the paragraph can change its position. Stop following
    // it once the reader interacts or the chapter is replaced.
    let following = true
    const stop = () => { following = false }
    const align = () => {
      if (following && target.isConnected) target.scrollIntoView({ block: 'start' })
    }
    for (const child of elements.chapterContent.children) {
      if (child === target) break
      const image = child.querySelector('img')
      if (image && !image.complete) {
        image.addEventListener('load', align, { once: true })
        image.addEventListener('error', align, { once: true })
      }
    }
    for (const event of ['pointerdown', 'wheel', 'keydown']) {
      window.addEventListener(event, stop, { once: true, passive: true })
    }
    align()
  }

  function renderChapter(isInitialRender, route) {
    const chapter = state.book.chapters[state.chapter]
    const content = document.createDocumentFragment()
    let firstImagePromise = null

    chapter.blocks.forEach((block,index) => {
      if (index === 0 && block.text === chapter.title) return
      if (Object.prototype.hasOwnProperty.call(block, 'text')) {
        const paragraph = document.createElement('p')
        paragraph.textContent = block.text
        paragraph.phonehwBlock = index
        if (index === route?.block) paragraph.className = 'route-target'
        content.append(paragraph)
        return
      }

      const isFirstImage = isInitialRender && firstImagePromise === null
      const rendered = appendImage(block, isFirstImage)
      if (isFirstImage) firstImagePromise = rendered.imagePromise
      content.append(rendered.figure)
    })

    elements.chapterContent.replaceChildren(content)
    updateProgress()
    updateBookmarkButton()
    updateControls()

    return firstImagePromise
  }

  // Called only from the native draft preview. Never navigate or save progress here.
  window.phonehwContext = () => {
    if (!state.ready) return {}
    const context = { chapter: state.chapter, title: state.book.chapters[state.chapter].title.slice(0, 100) }
    const selection = window.getSelection?.()
    const content = elements.chapterContent
    const selected = selection && !selection.isCollapsed && content.contains(selection.anchorNode) &&
      content.contains(selection.focusNode)
    if (selected) context.selectedText = String(selection).slice(0, 300)
    const paragraphs = Array.from(content.children).filter(child => Number.isInteger(child.phonehwBlock))
    const current = selected ? paragraphs.find(p => p.contains(selection.anchorNode)) :
      paragraphs.find(p => {
        const rect = p.getBoundingClientRect()
        return rect.bottom > 0 && rect.top < window.innerHeight
      })
    if (current) context.route = { kind: 'reader.paragraph', chapter: state.chapter, block: current.phonehwBlock }
    return context
  }

  function updateBookmarkButton() {
    const isSaved = state.bookmarks.includes(state.chapter)
    elements.bookmarkLabel.textContent = isSaved ? '移除书签' : '加入书签'
    elements.bookmarkIcon.textContent = isSaved ? '✓' : '＋'
    elements.bookmark.classList.toggle('is-saved', isSaved)
  }

  function renderBookmarks() {
    const list = document.createDocumentFragment()
    const bookmarks = state.bookmarks.slice().sort((a, b) => a - b)

    elements.bookmarkCount.textContent = String(bookmarks.length)
    elements.emptyBookmarks.hidden = bookmarks.length > 0

    bookmarks.forEach(chapterIndex => {
      const chapter = state.book.chapters[chapterIndex]
      const item = document.createElement('li')
      item.className = 'bookmark-item'

      const button = document.createElement('button')
      button.className = 'bookmark-link'
      button.type = 'button'
      button.disabled = !state.ready

      const dot = document.createElement('span')
      dot.className = 'bookmark-dot'
      dot.setAttribute('aria-hidden', 'true')
      const number = document.createElement('span')
      number.className = 'bookmark-chapter'
      number.textContent = '第 ' + String(chapterIndex + 1) + ' 章'
      const title = document.createElement('span')
      title.className = 'bookmark-title'
      title.textContent = chapter.title
      const open = document.createElement('span')
      open.className = 'bookmark-open'
      open.setAttribute('aria-hidden', 'true')
      open.textContent = '↗'

      button.append(dot, number, title, open)
      button.addEventListener('click', () => {
        state.chapter = chapterIndex
        renderChapter(false)
        renderBookmarks()
        saveProgress('已跳转到书签章节')
        window.scrollTo({ top: 0, behavior: 'smooth' })
      })
      item.append(button)
      list.append(item)
    })

    elements.bookmarkList.replaceChildren(list)
    updateControls()
  }

  function saveProgress(successMessage) {
    try {
      const saved = PhoneHW.writeData('reading', JSON.stringify({
        ...JSON.parse(PhoneHW.readData('reading') || '{}'),
        chapter: state.chapter,
        bookmarks: state.bookmarks.slice().sort((a, b) => a - b)
      }))
      if (saved !== true) {
        setStatus('保存失败，请稍后重试', true)
        return false
      }
      setStatus(successMessage || '阅读进度已保存', false)
      return true
    } catch (_) {
      setStatus('保存失败，请稍后重试', true)
      return false
    }
  }

  function navigateToChapter(chapterIndex, message) {
    state.chapter = chapterIndex
    renderChapter(false)
    renderBookmarks()
    saveProgress(message)
  }

  function wireButtons() {
    elements.previous.addEventListener('click', () => {
      if (!state.ready || state.chapter <= 0) return
      navigateToChapter(state.chapter - 1, '已回到上一章')
    })

    elements.next.addEventListener('click', () => {
      if (!state.ready || state.chapter >= state.book.chapters.length - 1) return
      navigateToChapter(state.chapter + 1, '已进入下一章')
    })

    elements.bookmark.addEventListener('click', () => {
      if (!state.ready) return
      if (state.bookmarks.includes(state.chapter)) {
        state.bookmarks = state.bookmarks.filter(index => index !== state.chapter)
        setStatus('已移除本章书签', false)
      } else {
        state.bookmarks = state.bookmarks.concat(state.chapter).sort((a, b) => a - b)
      }
      updateBookmarkButton()
      renderBookmarks()
      saveProgress(state.bookmarks.includes(state.chapter) ? '已添加本章书签' : '已移除本章书签')
    })

    elements.back.addEventListener('click', () => {
      if (!state.ready) return
      if (!saveProgress('阅读进度已保存')) return
      try {
        PhoneHW.close()
      } catch (_) {
        setStatus('返回设备页面失败', true)
      }
    })
  }

  async function initialize() {
    try {
      if (typeof PhoneHW === 'undefined') throw new Error('设备阅读接口不可用。')

      const version = PhoneHW.version()
      state.version = version
      document.body.classList.remove('v1', 'v2')
      document.body.classList.add(version.startsWith('1.') ? 'v1' : 'v2')
      elements.version.textContent = '阅读器 v' + version

      state.book = validateBook(PhoneHW.readAsset('library/book.json'))
      const progress = readProgress(PhoneHW.readData('reading'), state.book.chapters.length)
      const route = readRoute()
      state.chapter = route?.chapter ?? progress.chapter
      state.bookmarks = progress.bookmarks

      renderBookmarks()
      const firstImageLoaded = renderChapter(true, route)
      await firstImageLoaded

      if (readyCalled) return
      if (route) {
        focusParagraph(elements.chapterContent.querySelector('.route-target'))
        PhoneHW.acceptRoute()
      }
      readyCalled = true
      PhoneHW.ready()
      state.ready = true
      updateControls()
      setStatus(route ? '已定位到搜索结果' : '离线书籍已就绪', false)
    } catch (error) {
      const message = error && error.message ? String(error.message) : '读取本地书籍失败。'
      showError(message)
    }
  }

  wireButtons()
  initialize()
})()
