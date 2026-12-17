import { appContext } from "rapp";
import { ContactCardScene } from "./ContactCardScene";

export function main(argv: string[]) {
    return appContext.runScene(ContactCardScene)
}
