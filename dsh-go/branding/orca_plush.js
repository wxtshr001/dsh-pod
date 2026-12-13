function orcaDorsal(root, fin, surface, Mesh, Shape, ExtrudeGeometry, SphereGeometry, Material) {
  // The fin sweeps back from the spine, clear of the head accessory.
  const profile = new Shape()
  profile.moveTo(-0.15, 0)
  profile.bezierCurveTo(-0.1, 0.07, 0.01, 0.22, 0.14, 0.25)
  profile.bezierCurveTo(0.08, 0.16, 0.07, 0.08, 0.13, 0)
  profile.closePath()
  const dorsal = new Mesh(new ExtrudeGeometry(profile, {
    depth: 0.032, bevelSize: 0.01, bevelThickness: 0.015, bevelSegments: 4,
  }), fin)
  dorsal.rotation.y = Math.PI / 2
  dorsal.position.set(-0.016, 0.33, -0.08)
  dorsal.castShadow = true
  root.add(dorsal)

  const ivory = new Material({ color: 0xf4f9ff, roughness: 0.9 })
  for (const side of [-1, 1]) {
    const { p, n } = surface(0.19, side > 0 ? 0.30 : Math.PI - 0.30)
    const patch = new Mesh(new SphereGeometry(0.064, 20, 12), ivory)
    patch.scale.set(1.36, 0.67, 0.25)
    patch.position.copy(p).addScaledVector(n, 0.003)
    patch.lookAt(p.clone().add(n))
    patch.rotateZ(side * 0.25)
    root.add(patch)
  }
}
