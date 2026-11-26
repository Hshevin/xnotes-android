import UIKit
import XNotesKit

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {}

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var sceneId: String = "default"

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options connectionOptions: UIScene.ConnectionOptions) {
        guard let scene = scene as? UIWindowScene else { return }
        let id = session.persistentIdentifier.isEmpty ? "default" : session.persistentIdentifier
        self.sceneId = id
        let window = UIWindow(windowScene: scene)
        window.rootViewController = HomeKt.rootViewController(sceneId: id)
        self.window = window
        window.makeKeyAndVisible()
        for context in connectionOptions.urlContexts {
            SceneUrlOpener.shared.deliver(sceneId: id, url: context.url)
        }
    }

    func scene(_ scene: UIScene, openURLContexts URLContexts: Set<UIOpenURLContext>) {
        for context in URLContexts {
            SceneUrlOpener.shared.deliver(sceneId: sceneId, url: context.url)
        }
    }
}
