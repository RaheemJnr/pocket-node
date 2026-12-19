import SwiftUI

/// How far a deposit is through its 180-epoch cycle, Android's
/// `CompensationProgressBar`: green while early, amber in the suggested
/// withdraw window, red at the very end, on a dark track.
struct CompensationProgressBar: View {
    let progress: Double
    let phase: DaoCyclePhase

    var body: some View {
        Canvas { context, size in
            let radius = size.height / 2
            let track = Path(roundedRect: CGRect(origin: .zero, size: size), cornerRadius: radius)
            context.fill(track, with: .color(Theme.daoTrack))
            let width = size.width * min(max(progress, 0), 1)
            guard width > 0 else { return }
            let fill = Path(
                roundedRect: CGRect(x: 0, y: 0, width: width, height: size.height),
                cornerRadius: radius
            )
            context.fill(fill, with: .color(color))
        }
        .frame(height: 6)
        .accessibilityElement()
        .accessibilityLabel(DaoCopy.compensationCycle)
        .accessibilityValue(DaoCopy.percentValue(Int((min(max(progress, 0), 1) * 100).rounded())))
    }

    private var color: Color {
        switch phase {
        case .normal: return Theme.daoGreen
        case .suggested: return Theme.daoCycleSuggested
        case .ending: return Theme.daoCycleEnding
        }
    }
}
