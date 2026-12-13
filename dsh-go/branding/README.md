# 黑虎鲸 · DSH Pod

![黑虎鲸的 20 组动作](concepts/orca-pet-20poses-preview.png)

**想试桌宠？** 用下面的构建命令生成 `build/orca-pet.zip`，将 ZIP 传到手机。在支持导入桌宠的 DSH Go 版本中，打开「设置 → 宠物设置 → 导入」，直接选择 ZIP。导入桌宠不会改变启动图标。

## 素材

| 目录 | 内容 |
| --- | --- |
| [桌宠](assets/pets/orca-pet/) | 20 组动画，包含 12 种状态和 4 种交互反应的映射 |
| [品牌图形](assets/brand/) | 浅色、深色、单色字形和底板 SVG |
| [Android 图标](android_res/) | 5 档屏幕密度，每档包含 4 套主题的标准、圆形和前景图标，另含通知图标与 3 张桌面小组件插图 |
| [贴纸](assets/star/) 和 [活动动画](assets/whale/) | 2 张 WebP 贴纸和 4 档波动精灵表 |
| [原始素材](concepts/) | [极简图标](concepts/icon_minimal.jpg)、[贴纸](concepts/star_sticker.jpg) 和 5 张动作原图 |

## 从素材重建

在仓库根目录使用已有 Pillow 和 NumPy 的 Python 环境。脚本从本目录读取原图，更新资源与预览，并将桌宠打包到仓库的 `build/` 目录。

```sh
python dsh-go/branding/build_orca_assets.py
python -m unittest discover -s dsh-go/branding
```

桌宠包依照清单中的 AGPL-3.0 提供，其他源图和品牌图形的授权范围见[素材声明](../../ASSETS.md)。

## Android 源码快照

在仓库根目录执行[源码导出脚本](../prepare_source.py)，输入为可信的上游 Git 仓库。脚本只读取固定提交，不修改上游工作区。输出路径必须尚不存在。

~~~sh
python -B dsh-go/prepare_source.py /path/to/dsh-Go --out build/dsh-pod-local
~~~

导出过程中，`stage_pod_assets(root)` 仅处理临时的 Android 源码副本。它替换旧桌宠、资源注册表、通知和桌面小组件图标，重建 Flutter 品牌字形、开屏动画轮廓及徽章。鲸屿源代码和内置离线场景同步使用虎鲸模型细节，原有房间协议键保持兼容。原版预渲染封面和剪影已移除，改用虎鲸贴纸作为后备图。可选的 Live2D 模型包不随快照分发。

快照不带旧资源备份。旧的测试侧包不随源码更新。编译后需核对 APK 资源、开屏动画、主题切换、宠物选择、通知栏及桌面小组件，详见[发行前检查](../../docs/RELEASE.md)。

## 独立调试

`apply_orca_branding.py /path/to/dsh-Go --check` 只预览基础素材的替换范围。仅在专用且可信的源码副本上使用 `--apply`，它会执行该副本的 `app/tool/make_brand_mark.py`，并将替换前的文件备份到同级 `orca-backup-*/app`。这个独立调试入口没有完整导出流程中的发行清理步骤。
