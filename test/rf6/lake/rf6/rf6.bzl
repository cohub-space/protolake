"""The rf6 harness's aspect (E11 case 5): cacheable actions salted per Bazel invocation.

The lake's .bazelrc applies it to every top-level target of every build and run
(`build --aspects=//rf6:rf6.bzl%rf6_salt`, `build --output_groups=+rf6_salt`). For each
target it makes three actions:

- hit: reads hit.txt, which the harness's Bazel shim writes per invocation from the
  command and its targets, so the same invocation in every pass has the same key and
  finds the entry the seed pass uploaded: a cached hit.
- miss: reads miss.txt, which the shim writes fresh for every invocation of every pass:
  a cacheable action that runs locally, whose result Bazel uploads unless uploads are off.
- miss_env: the same input with the default shell environment, so it carries every
  variable the lake's .bazelrc forwards with --action_env, a registry token included.

Both the hit and the miss actions use absolute tool paths, since the plain actions run
with an empty environment (--incompatible_strict_action_env and no default shell env).
"""

def _rf6_salt_impl(target, ctx):
    outputs = []
    for kind, salt, shell_env in [
        ("hit", ctx.file._hit, False),
        ("miss", ctx.file._miss, False),
        ("miss_env", ctx.file._miss, True),
    ]:
        out = ctx.actions.declare_file("rf6_%s.%s.txt" % (ctx.label.name, kind))
        ctx.actions.run_shell(
            inputs = [salt],
            outputs = [out],
            command = "/bin/cat \"$1\" > \"$2\" && /bin/echo \"$3\" >> \"$2\"",
            arguments = [salt.path, out.path, kind],
            use_default_shell_env = shell_env,
            mnemonic = "Rf6Salt",
            progress_message = "rf6 %s action for %s" % (kind, ctx.label),
        )
        outputs.append(out)
    return [OutputGroupInfo(rf6_salt = depset(outputs))]

rf6_salt = aspect(
    implementation = _rf6_salt_impl,
    attr_aspects = [],
    attrs = {
        "_hit": attr.label(default = "//rf6:hit.txt", allow_single_file = True),
        "_miss": attr.label(default = "//rf6:miss.txt", allow_single_file = True),
    },
)
