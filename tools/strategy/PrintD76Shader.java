// Print the app's generated shader, not a separately edited excerpt of it.
import com.silverlab.film.engine.FilmShaders;
class PrintD76Shader {
    public static void main(String[] args) {
        System.out.print(FilmShaders.INSTANCE.getSILVER_EMULSION_FRAG());
    }
}

