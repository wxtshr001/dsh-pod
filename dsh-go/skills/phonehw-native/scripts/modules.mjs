// Runtime 6 changes the DEX layout only; native ABI and older packages stay stable.
export const moduleId = /^[a-z][a-z0-9-]{0,31}$/

export function artifactPath(spec, module) {
  if (spec.schema === 3 && spec.minRuntime === 6 && module.type === 'dex')
    return `modules/${module.id}/backend.dex`
  return module.type === 'dex' ? 'backend.dex' : 'backend.so'
}

export function binaries(spec) {
  const modules = spec.schema === 3 ? spec.modules : [spec.backend]
  return modules.filter(m => m?.type === 'native' || m?.type === 'dex')
    .map(m => [m.type, artifactPath(spec, m)])
}
