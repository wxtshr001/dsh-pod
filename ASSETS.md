# DSH Pod assets

## Brand and artwork inventory

The current worktree contains the following candidate DSH Pod materials, separate from the AGPL-3.0 code grant unless a file or package manifest says otherwise:

- DSH Pod brand graphics and generated Android launcher artwork in `dsh-go/branding/assets/brand/` and `dsh-go/branding/android_res/`.
- The original Orca pet artwork, source images, animation sheets, and preview images in `dsh-go/branding/assets/pets/orca-pet/` and `dsh-go/branding/concepts/`.
- Original stickers and Orca activity sprites in `dsh-go/branding/assets/star/` and `dsh-go/branding/assets/whale/`.

The Orca pet package currently identifies its license as AGPL-3.0 in `pack.json`; verify that the person applying that license has the rights to do so before release. Ownership and licensing authority for the DSH Pod name, logos, and other project artwork are pending verification. This notice makes no claim of registered trademark rights and grants no separate permission to reuse these materials.

The DSH Pod development sources are public. No official APK has been released. Verify the source and rights for the artwork, and confirm that generated assets match the ones in any future APK before describing them as release assets.

## DSH Go upstream materials

The DSH Go name, logos, and mascot artwork are excluded from the upstream code license. This repository's own license does not grant permission to reuse them. The upstream asset list is available at [`ccch1mneyyy/dsh-Go/ASSETS.md`](https://github.com/ccch1mneyyy/dsh-Go/blob/c38c48e12ca8f44ff39259394892c1704d144048/ASSETS.md).

The candidate DSH Pod brand package is intended to replace upstream DSH Go artwork in a derivative build. Audit the complete Flutter source tree and final APK for upstream launcher icons, generated brand glyphs, mascot packages, stickers, whale graphics, screenshots, and banners before binary distribution. A clean source asset folder alone does not verify the APK.

## Third-party assets

No license grant for third-party brand artwork or external mascot packs is made by this file. Any third-party fonts, models, images, libraries, or runtime assets added later must be listed with their source, version, copyright, license, and required notices in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) and in the distributed artifact when required.
