package com.doing.browser

/**
 * 在页面任何脚本执行之前注入的防御脚本。
 *
 * 目标只有一个：让网页没办法在你没动手的情况下，自己跳出去。
 *
 * 覆盖的手法：
 *  1. 摇一摇 —— 页面监听 devicemotion / deviceorientation，加速度一变就跳
 *  2. 自动开窗 —— window.open 被脚本调用
 *  3. meta refresh —— 页面用标签自动重定向
 *  4. 传感器 API 本身 —— 直接让构造函数失效
 *
 * 注意：这段代码在 document 刚创建时执行，document.documentElement 可能还是 null，
 * 所有操作都必须容错，任何异常都不能中断后续注入。
 */
object JsInjector {

    const val DOCUMENT_START: String = """
(function () {
  'use strict';

  var SENSOR_EVENTS = ['devicemotion', 'deviceorientation', 'deviceorientationabsolute'];

  function isSensorEvent(type) {
    return typeof type === 'string' && SENSOR_EVENTS.indexOf(type.toLowerCase()) !== -1;
  }

  // 1. 拦截传感器事件注册：页面收不到摇一摇的回调，自然不会跳
  try {
    var rawAdd = EventTarget.prototype.addEventListener;
    EventTarget.prototype.addEventListener = function (type, listener, options) {
      if (isSensorEvent(type)) {
        return undefined;
      }
      return rawAdd.call(this, type, listener, options);
    };
  } catch (e) {}

  // 2. 让传感器构造函数失效（有些页面直接 new DeviceMotionEvent 探测）
  try {
    ['DeviceMotionEvent', 'DeviceOrientationEvent'].forEach(function (name) {
      try {
        Object.defineProperty(window, name, {
          configurable: false,
          get: function () { return undefined; },
          set: function () {}
        });
      } catch (e) {}
    });
  } catch (e) {}

  // 3. 禁掉脚本自动开窗
  try {
    window.open = function () { return null; };
  } catch (e) {}

  // 4. 清理 meta refresh：包含后续动态插入的
  try {
    var killRefresh = function () {
      try {
        var metas = document.querySelectorAll('meta[http-equiv]');
        for (var i = 0; i < metas.length; i++) {
          var eq = (metas[i].getAttribute('http-equiv') || '').toLowerCase();
          if (eq === 'refresh' && metas[i].parentNode) {
            metas[i].parentNode.removeChild(metas[i]);
          }
        }
      } catch (e) {}
    };
    killRefresh();
    try {
      document.addEventListener('DOMContentLoaded', killRefresh, { once: true });
    } catch (e) {}
    try {
      var root = document.documentElement || document;
      if (window.MutationObserver && root) {
        new MutationObserver(killRefresh).observe(root, { childList: true, subtree: true });
      }
    } catch (e) {}
  } catch (e) {}

  // 5. 打标记：供原生层判断这次跳转是不是用户自己点的
  try {
    var mark = function () { window.__doingUserGesture = true; };
    ['touchstart', 'touchend', 'mousedown', 'click'].forEach(function (t) {
      try { document.addEventListener(t, mark, true); } catch (e) {}
    });
  } catch (e) {}
})();
"""
}
