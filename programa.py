from flask import Flask, render_template_string, request, jsonify
from werkzeug.security import generate_password_hash, check_password_hash
import sqlite3

app = Flask(__name__)

# Configurações de banco de dados
db_name = 'rh.db'
conn = sqlite3.connect(db_name)
cursor = conn.cursor()

# Criar tabela se não existir
cursor.execute('''
    CREATE TABLE IF NOT EXISTS funcionarios (
        id INTEGER PRIMARY KEY,
        nome TEXT NOT NULL,
        cpf TEXT NOT NULL,
        email TEXT NOT NULL,
        senha TEXT NOT NULL
    )
''')
conn.commit()

# Renderizar página de login
@app.route('/')
def index():
    return render_template_string('''
    <html>
        <body>
            <h1>Área Restrita</h1>
            <form action="" method="post">
                <input type="text" name="cpf" placeholder="CPF">
                <input type="password" name="senha" placeholder="Senha">
                <button type="submit">Entrar</button>
            </form>
        </body>
    </html>
    ''')

# Verificar login e redirecionar para página principal
@app.route('/', methods=['POST'])
def login():
    cpf = request.form['cpf']
    senha = generate_password_hash(request.form['senha'])

    cursor.execute('SELECT * FROM funcionarios WHERE cpf = ?', (cpf,))
    resultado = cursor.fetchone()

    if resultado and check_password_hash(resultado[4], senha):
        return render_template_string('''
            <html>
                <body>
                    <h1>Bem-vindo, {{ nome }}!</h1>
                    <p>Clique nos links abaixo para acessar as funcionalidades:</p>
                    <ul>
                        <li><a href="/funcionarios">Funcionários</a></li>
                        <li><a href="/legislacoes">Legislações</a></li>
                    </ul>
                </body>
            </html
        ''', nome=resultado[1])
    else:
        return 'Login inválido'

# Renderizar página de funcionários
@app.route('/funcionarios')
def funcionarios():
    cursor.execute('SELECT * FROM funcionarios')
    resultado = cursor.fetchall()

    html = '<html><body>'
    for func in resultado:
        html += f'''
            <h2>{func[1]}</h2>
            <p>CPF: {func[2]}</p>
            <p>E-mail: {func[3]}</p>
            <hr>
        '''
    html += '</body></html>'

    return html

# Renderizar página de legislações
@app.route('/legislacoes')
def legislacoes():
    cursor.execute('SELECT * FROM funcionarios')
    resultado = cursor.fetchall()

    html = '<html><body>'
    for func in resultado:
        html += f'''
            <h2>{func[1]}</h2>
            <p>CPF: {func[2]}</p>
            <p>E-mail: {func[3]}</p>
            <hr>
        '''
    html += '</body></html>'

    return html

# Iniciar servidor
if __name__ == '__main__':
    app.run(debug=True)
