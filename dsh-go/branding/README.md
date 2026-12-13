# Android 资源构建

完整应用请使用[源码导出流程](../../docs/RELEASE.md)。生成资源需要 Pillow 和 NumPy。

```sh
python dsh-go/branding/build_orca_assets.py
python -m unittest discover -s dsh-go/branding
```

## 独立调试

`apply_orca_branding.py /path/to/dsh-Go --check` 只预览基础素材的替换范围。仅在专用且可信的源码副本上使用 `--apply`，它会执行该副本的 `app/tool/make_brand_mark.py`，并将替换前的文件备份到同级 `orca-backup-*/app`。这个独立调试入口没有完整导出流程中的发行清理步骤。
