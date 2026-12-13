using PhonePeriph.Agent.Features;

namespace PhonePeriph.Agent.UI;

public enum WindowsFeatureTone
{
    Neutral,
    Info,
    Active,
    Warning,
    Error
}

public sealed record WindowsFeatureDisplayStatus(
    string BadgeText,
    WindowsFeatureTone Tone,
    string? DetailHint = null,
    bool NeedsVbCable = false,
    bool NeedsPhoneConfirmation = false);

public static class FeatureDisplayStatusResolver
{
    public static WindowsFeatureDisplayStatus ResolveAudioFeature(
        string featureId,
        bool enabled,
        bool connected,
        FeatureState localState,
        FeatureState remoteState,
        bool vbCableAvailable,
        bool useWavFileSink)
    {
        bool isMicMissingVbCable = featureId == MicFeature.FeatureId && !useWavFileSink && !vbCableAvailable;

        if (localState.Status == FeatureStatus.Error)
        {
            return new WindowsFeatureDisplayStatus(
                "Error",
                WindowsFeatureTone.Error,
                DetailHint: localState.Detail ?? "Feature error",
                NeedsVbCable: isMicMissingVbCable);
        }

        if (remoteState.Status == FeatureStatus.Error)
        {
            return new WindowsFeatureDisplayStatus(
                "Phone error",
                WindowsFeatureTone.Error,
                DetailHint: remoteState.Detail ?? "Phone feature error",
                NeedsVbCable: isMicMissingVbCable);
        }

        if (isMicMissingVbCable)
        {
            return new WindowsFeatureDisplayStatus(
                "VB-Cable required",
                WindowsFeatureTone.Warning,
                DetailHint: "Install VB-Audio Virtual Cable (CABLE Input) or switch to WAV file sink in Settings.",
                NeedsVbCable: true);
        }

        if (remoteState.Status == FeatureStatus.NeedsUserAction)
        {
            string hint = featureId == PhoneAudioFeature.FeatureId
                ? "Confirm audio cast permission on your phone."
                : "Confirm microphone permission or start it on your phone.";
            return new WindowsFeatureDisplayStatus(
                "Confirm on phone",
                WindowsFeatureTone.Warning,
                DetailHint: hint,
                NeedsPhoneConfirmation: true);
        }

        if (!enabled)
        {
            return new WindowsFeatureDisplayStatus("Off", WindowsFeatureTone.Neutral);
        }

        if (!connected)
        {
            return new WindowsFeatureDisplayStatus(
                "Enabled",
                WindowsFeatureTone.Info,
                DetailHint: "Starts automatically when your phone connects.");
        }

        if (localState.Status == FeatureStatus.Active && remoteState.Status == FeatureStatus.Active)
        {
            return new WindowsFeatureDisplayStatus("Working", WindowsFeatureTone.Active);
        }

        if (localState.Status == FeatureStatus.Starting || remoteState.Status == FeatureStatus.Starting)
        {
            return new WindowsFeatureDisplayStatus("Starting...", WindowsFeatureTone.Info);
        }

        if (localState.Status == FeatureStatus.Active || remoteState.Status == FeatureStatus.Active)
        {
            return new WindowsFeatureDisplayStatus("Working", WindowsFeatureTone.Active);
        }

        return new WindowsFeatureDisplayStatus("Enabled", WindowsFeatureTone.Info);
    }

    public static WindowsFeatureDisplayStatus ResolveInputControl(
        bool connected,
        FeatureState mouseLocal,
        FeatureState mouseRemote,
        FeatureState keyboardLocal,
        FeatureState keyboardRemote)
    {
        if (!connected)
        {
            return new WindowsFeatureDisplayStatus("Waiting for phone", WindowsFeatureTone.Neutral);
        }

        bool mouseActive = mouseLocal.Status == FeatureStatus.Active || mouseRemote.Status == FeatureStatus.Active;
        bool kbActive = keyboardLocal.Status == FeatureStatus.Active || keyboardRemote.Status == FeatureStatus.Active;

        return (mouseActive, kbActive) switch
        {
            (true, true) => new WindowsFeatureDisplayStatus("Mouse & Keyboard active", WindowsFeatureTone.Active),
            (true, false) => new WindowsFeatureDisplayStatus("Air Mouse working", WindowsFeatureTone.Active),
            (false, true) => new WindowsFeatureDisplayStatus("Keyboard working", WindowsFeatureTone.Active),
            _ => new WindowsFeatureDisplayStatus("Ready", WindowsFeatureTone.Info)
        };
    }
}
