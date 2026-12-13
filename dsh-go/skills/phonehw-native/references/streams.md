# 前台传感器和定位订阅

先查询 `sh "$S" capabilities`，仅当返回的 `host.sensorStream` 或 `host.locationStream` 明确为 `true` 时使用对应接口。托管工程的 `permissions` 按需加入 `"sensors"` 和 `"location"`；无需定位时不要声明 `location`。内联页面不支持。只有已激活且处于前台的页面可访问。

先调用 `PhoneHW.ready()`，然后由用户在页面的真实点击回调中立即调用 `PhoneHW.stream("start", JSON.stringify({type: ...}))`。每次 start 都需要独立点击，包括重新开始和订阅不同类型。支持的类型：`accelerometer`、`gyroscope`、`magnetometer`、`light`、`proximity`、`pressure` 和 `location`。前六项需要 `sensors`，定位需要 `location`。同步返回值为 JSON 字符串：`{"accepted":true}` 只表示请求已受理，或返回 `error`；实际结果通过 `window.onPhoneHWStream` 异步回调。

```js
window.onPhoneHWStream = e => {
  if (e.state === "sample" && e.type === "accelerometer") {
    // e.values 是 [x, y, z]，单位为 m/s²。
    renderAcceleration(e.values);
  } else if (e.state === "sample" && e.type === "location") {
    // 只处理 e.latitude、e.longitude 和可能存在的 e.accuracy（米）。
    renderLocation(e.latitude, e.longitude, e.accuracy);
  } else if (e.state === "error") {
    showError(e.type, e.error);
  }
};
startButton.onclick = () => {
  const result = JSON.parse(PhoneHW.stream("start", JSON.stringify({type: "accelerometer"})));
  if (result.error) showError("accelerometer", result.error);
};
stopButton.onclick = () => PhoneHW.stream("stop", JSON.stringify({type: "accelerometer"}));
```

事件的 `state` 为 `started`、`sample`、`stopped` 或 `error`，失败可能为 `unavailable`、`cancelled`、`busy`、`permission_denied` 或 `permission_unavailable`。传感器样本的 `values`：加速度为 m/s²、陀螺仪为 rad/s、磁场为 μT，均为 `[x,y,z]`；光照为 lux、接近为 cm、气压为 hPa，均为单值数组。传感器读取间隔至少 250 毫秒，所有传感器合计每个一秒窗口最多发送 10 次；实际速率取决于设备与其他订阅。定位读取间隔至少 5 秒，仅提供坐标与可用时的精度，不提供历史、速度、高度或设备标识。

定位每次开始均需在宿主原生对话框明确确认，还需要 Android 前台位置授权。Android 清单已声明 `ACCESS_COARSE_LOCATION` 和 `ACCESS_FINE_LOCATION`；用户选择近似位置时只按系统授权使用近似位置。首次系统授权完成后不会自动开始采集，请用户再次点按并确认；若页面当时仍在前台，可能收到 `permission_granted` 或拒绝事件。系统弹窗可能暂停页面，所以不要依赖一定能收到该事件。设备没有可用传感器或定位提供程序时会收到 `unavailable`。

`stop` 按类型注销，不需要点击；页面暂停、离开、导航或销毁时宿主自动停止所有订阅，不会在恢复后自动重启，也不保证向已隐藏页面发送 stopped。页面应清理自己的显示与定时器，恢复后由用户再次点按。不要静默保存或传输原始位置与传感器数据。
