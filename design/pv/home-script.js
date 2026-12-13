
var grid = document.getElementById('grid');
var editBtn = document.getElementById('editBtn');
var bookmarks = [];

function initial(title, url) {
  var t = String(title || '').trim();
  if (t) {
    var first = t.charAt(0);
    return /[a-z]/i.test(first) ? first.toUpperCase() : first;
  }
  var host = '';
  try { host = new URL(url).hostname.replace(/^www\./, ''); } catch (e) { host = ''; }
  return host ? host.charAt(0).toUpperCase() : '·';
}

function escapeHtml(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;')
    .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

function render(list) {
  bookmarks = Array.isArray(list) ? list : [];
  var html = '';
  for (var i = 0; i < bookmarks.length; i++) {
    var b = bookmarks[i];
    html += '<a class="site" href="' + escapeHtml(b.url) + '" data-id="' + b.id + '">'
      + '<span class="del" onclick="removeBookmark(event,' + b.id + ')">×</span>'
      + '<span class="mark">' + escapeHtml(initial(b.title, b.url)) + '</span>'
      + '<span class="name">' + escapeHtml(b.title || b.url) + '</span>'
      + '</a>';
  }
  if (bookmarks.length === 0) {
    html += '<div class="empty">还没有书签，打开网页后用菜单「加书签」添加</div>';
  }
  html += '<a class="site add" href="javascript:addHint()">'
    + '<span class="mark">＋</span><span class="name">添加</span></a>';
  grid.innerHTML = html;
}

function toggleEdit() {
  var editing = document.body.classList.toggle('editing');
  editBtn.textContent = editing ? '完成' : '编辑';
}

function removeBookmark(event, id) {
  event.preventDefault();
  event.stopPropagation();
  if (window.LincHome && LincHome.removeBookmark) {
    LincHome.removeBookmark(id);
  }
}

function addHint() {
  if (window.LincHome && LincHome.addHint) {
    LincHome.addHint();
  }
}

// 原生侧删除完成后回灌最新列表
window.LincBookmarks = render;

function go(e) {
  e.preventDefault();
  var v = document.getElementById('q').value.trim();
  if (!v) return false;
  if (/^https?:\/\//i.test(v)) {
    location.href = v;
  } else if (v.indexOf('.') > -1 && v.indexOf(' ') === -1) {
    location.href = 'https://' + v;
  } else {
    location.href = 'https://www.bing.com/search?q=' + encodeURIComponent(v);
  }
  return false;
}

// 原生桥在就等它灌数据（避免先画一版空白再被替换）；不在才自己画个空宫格兜底
if (!window.LincHome) { render([]); }
