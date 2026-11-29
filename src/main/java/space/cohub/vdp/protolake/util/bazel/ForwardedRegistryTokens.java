package space.cohub.vdp.protolake.util.bazel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The registry tokens a lake's build forwards to Bazel's actions, and the one thing ProtoLake
 * does about them: while either reaches a Bazel invocation that can build and that ProtoLake
 * starts ({@link BazelCommand}, through which it starts every one), that invocation ends its
 * options with {@link #NO_UPLOAD}, so Bazel uploads no result of an action it ran locally to a
 * remote cache, whatever configuration the build selected, and with none. A Bazel started some
 * other way, by hand or by the lake's {@code //tools:gazelle_wrapper} (which ProtoLake does not
 * run), gets no such option.
 *
 * <p>A lake's {@code .bazelrc} (ProtoLake's template) forwards both tokens to every action with
 * {@code --action_env}, so a token becomes part of each action's environment and key, and an
 * entry uploaded then could hold it. That upload is all this turns off: what a lake's own
 * configuration does with what its actions carry (a remote executor, a build-event upload, a
 * disk cache, an execution log) is the lake's.
 */
public final class ForwardedRegistryTokens {

    /** The tokens ProtoLake's {@code .bazelrc} template forwards to every action. */
    public static final List<String> NAMES = List.of("REGISTRY_TOKEN", "NPM_REGISTRY_TOKEN");

    /** The option an invocation that can build ends with while a token is forwarded. */
    public static final String NO_UPLOAD = "--remote_upload_local_results=false";

    // The commands read as running actions, and so as able to upload their results. info, query,
    // cquery, aquery, fetch and clean run none.
    //
    // Two known differences from the way Bazel reads a command line; ProtoLake passes neither:
    // - mobile-install runs actions too, and is not in the set;
    // - a startup option that takes its value as a separate word before the command
    //   (--output_base /path build): command() would read the value as the command.
    private static final Set<String> BUILD_COMMANDS = Set.of("build", "run", "test", "coverage");

    private ForwardedRegistryTokens() {
    }

    /**
     * The token names in the environment a Bazel process receives: the one it inherits, and the
     * variables the caller adds ({@code extra}, may be null). A name set to the empty string
     * counts, since Bazel forwards it to the actions as set.
     */
    public static List<String> forwarded(Map<String, String> inherited, Map<String, String> extra) {
        List<String> names = new ArrayList<>();
        for (String name : NAMES) {
            if ((inherited != null && inherited.containsKey(name)) || (extra != null && extra.containsKey(name))) {
                names.add(name);
            }
        }
        return names;
    }

    /** Bazel's command word in {@code args}: the first argument that is not an option. */
    public static String command(List<String> args) {
        for (String arg : args) {
            if (!arg.startsWith("-")) {
                return arg;
            }
        }
        return "";
    }

    /** Whether the command in {@code args} can run actions, and so upload their results. */
    public static boolean canBuild(List<String> args) {
        return BUILD_COMMANDS.contains(command(args));
    }

    /**
     * {@code args} ending its options with {@link #NO_UPLOAD}: before the first {@code --} after
     * the command, which ends Bazel's options, or else at the end. Bazel takes the last value of an
     * option, so no earlier option, rc line or {@code --config} expansion turns the upload back on.
     */
    public static List<String> withNoUpload(List<String> args) {
        List<String> out = new ArrayList<>(args);
        int at = out.size();
        int command = out.indexOf(command(args));
        for (int i = command + 1; i < out.size(); i++) {
            if (out.get(i).equals("--")) {
                at = i;
                break;
            }
        }
        out.add(at, NO_UPLOAD);
        return out;
    }

    /** What a build log says when {@link #NO_UPLOAD} is passed: the variables by name, never a value. */
    public static String report(String command, List<String> forwarded) {
        boolean one = forwarded.size() == 1;
        return "Remote cache upload of locally run results is off for this bazel " + command + ": "
                + String.join(" and ", forwarded) + (one ? " is" : " are")
                + " forwarded to Bazel's actions (a lake's .bazelrc passes " + (one ? "it" : "them")
                + " with --action_env), so ProtoLake passes " + NO_UPLOAD + " last."
                + " A build that should write a cache forwards no registry token.";
    }
}
