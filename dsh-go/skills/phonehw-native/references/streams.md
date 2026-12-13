# 前台传感器和定位订阅

先查询 `sh "$S" capabilities`，仅当返回的 `host.sensorStream` 或 `host.locationStream` 明确为 `true` 时使用对应接口。托管工程的 `permissions` 按需加入 `"sensors"` 和 `"location"`；无需定位时不要声明 `location`。内联页面不支持。只有已激活且处于前台的页面可访问。

先调用 `PhoneHW.ready()`，再在用户真实点击时直接调用 `PhoneHW.stream("start", JSON.stringify({type: ...}))`。声明 `sensors` 后可订阅 `accelerometer`、`gyroscope`、`magnetometer`、`light`、`proximity` 和 `pressure`。声明 `location` 后可单独申请定位。同步返回的 `{"accepted":true}` 只表示请求已受理，实际结果通过 `window.onPhoneHWStream` 返回。

`host.groupedSensorStart === true` 时，一次点按后 1.5 秒内可以连续订阅多种普通传感器，每种限一次。例如「开始运动分析」依次启动加速度计与陀螺仪，分别处理每项的错误。重复启动、定位、相机、DEX 等需另一次点按。旧宿主或能力未知时，每次启动都用独立点击。`tap_required` 时提示用户再次点按，不循环重试。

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

事件的 `state` 为 `permission_granted`、`started`、`sample`、`stopped` 或 `error`，失败可能为 `unavailable`、`cancelled`、`busy`、`permission_denied` 或 `permission_unavailable`。传感器样本的 `values`：加速度为 m/s²、陀螺仪为 rad/s、磁场为 μT，均为 `[x,y,z]`；光照为 lux、接近为 cm、气压为 hPa，均为单值数组。传感器读取间隔至少 250 毫秒，所有传感器合计每个一秒窗口最多发送 10 次；实际速率取决于设备与其他订阅。定位读取间隔至少 5 秒，仅提供坐标与可用时的精度，不提供历史、速度、高度或设备标识。

定位每次开始均需在宿主原生对话框明确确认，还需要 Android 前台位置授权。Android 清单已声明 `ACCESS_COARSE_LOCATION` 和 `ACCESS_FINE_LOCATION`。用户选择近似位置时只使用近似位置。若系统弹窗暂停页面，原页面恢复前台后再收到授权结果。收到 `permission_granted` 后提示用户再次点按并确认，宿主不会自动开始采集。设备没有可用传感器或定位提供程序时会收到 `unavailable`。

`stop` 按类型注销，不需要点击；页面暂停、离开、导航或销毁时宿主自动停止所有订阅，不会在恢复后自动重启，也不保证向已隐藏页面发送 stopped。页面应清理自己的显示与定时器，恢复后由用户再次点按。不要静默保存或传输原始位置与传感器数据。
